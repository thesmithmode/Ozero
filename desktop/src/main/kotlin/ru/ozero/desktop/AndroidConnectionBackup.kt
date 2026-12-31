package ru.ozero.desktop

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.UUID
import org.json.JSONObject
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.BackupCipher
import ru.ozero.corebackup.BackupWarpSerializer
import ru.ozero.corebackup.BackupWarpSlot
import ru.ozero.corebackup.toConnectionWarpConfig
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.opera.OperaDesktopConfig
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.isSafeDesktopWarpProfileName
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.enginewarp.WarpIniBuilder

/**
 * Read-only interoperability with Android's legacy, static-key OZRB export.
 * It is NOT password-protected desktop OZBK. Only explicitly selected,
 * validated connection settings are transferred; no device identity or consent.
 */
internal object AndroidConnectionBackup {
    private const val MAX_BYTES = 10 * 1024 * 1024
    private const val ENVELOPE_VERSION = 1
    private const val HEADER_BYTES = 5

    fun isAndroidArchive(path: Path): Boolean = runCatching {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
            BackupCipher.isEncrypted(it.readNBytes(HEADER_BYTES))
        }
    }.getOrDefault(false)

    fun read(path: Path, existing: DesktopBackupData, requested: Set<BackupCategory>): AndroidConnectionTransfer =
        open(path).restore(existing, requested)

    fun open(path: Path): Document {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        require(Files.size(path) <= MAX_BYTES)
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        return try {
            parse(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun decode(
        bytes: ByteArray,
        existing: DesktopBackupData,
        requested: Set<BackupCategory>,
    ): AndroidConnectionTransfer = parse(bytes).restore(existing, requested)

    private fun parse(bytes: ByteArray): Document {
        require(bytes.size in HEADER_BYTES..MAX_BYTES && BackupCipher.isEncrypted(bytes))
        require(bytes[4].toInt() == ENVELOPE_VERSION) { "Unsupported Android backup envelope" }
        val plaintext = BackupCipher.decrypt(bytes)
        return try {
            val root = JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plaintext)).toString())
            val version = root.get("version") as? Int ?: error("Invalid Android backup version")
            require(version in 1..AppBackupData.CURRENT_VERSION)
            Document(root)
        } finally {
            plaintext.fill(0)
        }
    }

    class Document(private val root: JSONObject) {
        fun restore(existing: DesktopBackupData, requested: Set<BackupCategory>) = transfer(root, existing, requested)

        fun availableCategories(): Set<BackupCategory> =
            restore(
                DesktopBackupData(DesktopUserPreferences(), emptyList()),
                BackupCategory.standard + BackupCategory.GFVPN,
            ).data.categories
    }

    private fun transfer(
        root: JSONObject,
        existing: DesktopBackupData,
        requested: Set<BackupCategory>,
    ): AndroidConnectionTransfer {
        val needsGroups = BackupCategory.CORE in requested || BackupCategory.GFVPN in requested
        val singbox = if (needsGroups && root.has("singbox")) {
            AndroidSingboxBackup.parse(root.getJSONObject("singbox"))
        } else {
            null
        }
        val core = if (BackupCategory.CORE in requested) transferCore(root, existing, singbox) else null
        val base = core ?: AndroidConnectionTransfer(existing.copy(categories = emptySet()), false, 0)
        var restored = base.data
        if (BackupCategory.GFVPN in requested && singbox != null) {
            restored = restorePackages(singbox, restored)
        }
        var byeDpiSkipped = 0
        if (BackupCategory.MASQUE in requested && root.has("masque")) {
            val masque = root.getJSONObject("masque")
            val transport = MasqueTransport.valueOf(masque.getString("transport").uppercase(java.util.Locale.ROOT))
            val profile = masque.optionalText("profileJson")?.let { MasqueProfile.parse(it).exportJson() }
            restored = restored.copy(
                categories = restored.categories + BackupCategory.MASQUE,
                masqueProfileJson = profile,
                masqueTransport = transport.name,
            )
        }
        if (BackupCategory.BYEDPI in requested) {
            val byeDpi = AndroidByeDpiBackup.restore(root, existing.byeDpiSettings)
            byeDpiSkipped = byeDpi.skipped
            if (byeDpi.settings != null) {
                restored = restored.copy(
                    categories = restored.categories + BackupCategory.BYEDPI,
                    byeDpiSettings = byeDpi.settings,
                )
            }
        }
        if (restored.categories.isEmpty()) throw NoPortableAndroidConnectionsException()
        return AndroidConnectionTransfer(
            restored, base.pausedConnectedOnlyRefresh, base.omittedProfiles, byeDpiSkipped,
            omittedRoutingGroups = base.omittedRoutingGroups,
            routingGroupsNeedingConfirmation = base.routingGroupsNeedingConfirmation,
            warpProfilesWithDefaultRoutes = base.warpProfilesWithDefaultRoutes,
        )
    }

    private fun restorePackages(singbox: AndroidSingboxBackup, existing: DesktopBackupData): DesktopBackupData {
        // Android stores packs as ordinary subscriptions. Its row IDs and labels are local.
        // gfVPN cannot enforce the paused or VPN-only refresh policy of a Sing-box group.
        val packIds = singbox.groups.asSequence()
            .filter { it.autoUpdate && GfVpnPublicSource.isCyberportalPackUrl(it.url) }
            .map { it.url.substringAfterLast('/') }
            .toSet()
        if (packIds.isEmpty()) return existing
        val current = existing.gfVpnSettings ?: GfVpnV2Settings()
        val (local, other) = current.subscriptionUrls.partition(GfVpnPublicSource::isCyberportalPackUrl)
        // The offline cache keys include the exact saved URL, including an explicit HTTPS port.
        val saved = local.associateBy { it.substringAfterLast('/') }
        val packs = packIds.map { saved[it] ?: "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}/$it" }
        return existing.copy(
            categories = existing.categories + BackupCategory.GFVPN,
            gfVpnSettings = current.withEditedSources(
                current.manualLinks, other + packs, current.backendSpec, current.backendApiKey,
            ),
        )
    }

    private fun transferCore(
        root: JSONObject,
        existing: DesktopBackupData,
        singbox: AndroidSingboxBackup?,
    ): AndroidConnectionTransfer? {
        val settings = if (root.has("settings")) root.getJSONObject("settings") else JSONObject()
        val slots = if (root.has("warpSlots")) root.getJSONArray("warpSlots") else null
        val warp = slots?.takeIf { it.length() > 0 }?.let { slots ->
            require(slots.length() <= 50)
            val rows = (0 until slots.length()).map { BackupWarpSerializer.fromJson(slots.getJSONObject(it)) }
            require(rows.count { it.isActive } <= 1)
            require(rows.map { it.id.lowercase(Locale.ROOT) }.distinct().size == rows.size)
            rows.sortedByDescending { it.isActive }.map(::restoreWarpSlot)
        }
        val fptn = settings.optionalText("fptnToken")?.also {
            require(FptnDesktopTokenParser.parse(it) is FptnTokenParseResult.Parsed) { "Invalid Android FPTN token" }
        }
        val opera = restoreOpera(settings, existing.preferences)
        val (routing, omittedRoutingGroups, routingGroupsNeedingConfirmation) = restoreRouting(settings)
        val hasConnectionProfiles = singbox != null || warp != null || fptn != null
        if (!hasConnectionProfiles && opera == null && routing == null) return null
        val preferences = singbox?.preferences(opera ?: existing.preferences) ?: (opera ?: existing.preferences)
        val selection = if (warp != null && preferences.lastEngineId == WARP_ENGINE_ID) {
            preferences.copy(selectedServerId = WARP_PROFILE_ID_PREFIX + warp.first().id)
        } else {
            preferences
        }
        val data = existing.copy(
            categories = setOf(BackupCategory.CORE),
            preferences = selection,
            routingConfig = routing ?: existing.routingConfig,
            warpProfiles = warp ?: existing.warpProfiles,
            singboxProfileJson = if (singbox !=
                null
            ) {
                singbox.selectedProfile?.sourceJson
            } else {
                existing.singboxProfileJson
            },
            localSingboxProfileJson = if (singbox !=
                null
            ) {
                singbox.localProfile?.sourceJson
            } else {
                existing.localSingboxProfileJson
            },
            subscriptionGroups = singbox?.groups ?: existing.subscriptionGroups,
            containsSubscriptionSection = singbox != null,
            fptnToken = fptn ?: existing.fptnToken,
            containsFptnTokenSection = fptn != null,
        )
        return AndroidConnectionTransfer(
            data, singbox?.pausedConnectedOnlyRefresh == true,
            singbox?.omittedProfiles ?: 0, omittedRoutingGroups = omittedRoutingGroups,
            routingGroupsNeedingConfirmation = routingGroupsNeedingConfirmation,
            warpProfilesWithDefaultRoutes = warp?.size ?: 0,
        )
    }

    private fun restoreRouting(
        settings: JSONObject,
    ): Triple<ru.ozero.shared.routingui.RoutingConfig?, Int, Int> {
        // Android uses an empty string to clear its own policy. It has no portable
        // desktop equivalent; leave the existing desktop policy intact in that case.
        return if (settings.has("routingConfigJson") && !settings.isNull("routingConfigJson")) {
            val json = settings.get("routingConfigJson") as? String
                ?: throw IllegalArgumentException("Invalid Android routing policy")
            json.takeIf(String::isNotEmpty)?.let {
                // Android process names denote package IDs, not desktop executable names.
                val policy = DesktopRoutingConfigJson.fromJson(it)
                // Keep an ANY group after dropping that selector (which narrows its match set).
                // An ALL group cannot be weakened without broadening Direct or Block, so omit it.
                var omitted = 0
                var affected = 0
                val groups = policy.groups.mapNotNull { group ->
                    if (group.sources.processNames.isEmpty()) return@mapNotNull group
                    affected++
                    if (group.matchAll) {
                        omitted++
                        return@mapNotNull null
                    }
                    val portableSources = group.sources.copy(processNames = emptyList())
                    if (portableSources.isEmpty()) {
                        omitted++
                        null
                    } else {
                        group.copy(sources = portableSources)
                    }
                }
                Triple(policy.copy(groups = groups), omitted, affected)
            } ?: Triple(null, 0, 0)
        } else {
            Triple(null, 0, 0)
        }
    }

    private fun restoreOpera(settings: JSONObject, existing: DesktopUserPreferences): DesktopUserPreferences? {
        if (listOf("operaRegion", "operaSelection", "operaServerAddress").none(settings::has)) return null
        val config = OperaDesktopConfig.parse(
            JSONObject().put("region", settings.optionalText("operaRegion") ?: existing.operaRegion)
                .put("selection", settings.optionalText("operaSelection") ?: existing.operaSelection)
                .put("serverAddress", settings.optionalText("operaServerAddress"))
                .toString(),
        )
        return existing.copy(
            operaRegion = config.region.name,
            operaSelection = config.selection.name,
            operaServerAddress = config.serverAddress,
        )
    }

    private fun restoreWarpSlot(slot: BackupWarpSlot): DesktopWarpProfileSlot {
        val canonicalId = UUID.fromString(slot.id).toString()
        require(canonicalId == slot.id.lowercase(Locale.ROOT))
        require(isSafeDesktopWarpProfileName(slot.name))
        val config = slot.toConnectionWarpConfig()
        require(validWireGuardKey(config.privateKey) && validWireGuardKey(config.peerPublicKey)) {
            "Invalid Android WARP key material"
        }
        val tokens = listOf(
            config.privateKey, config.peerPublicKey, config.peerEndpoint,
            config.interfaceAddressV4, config.interfaceAddressV6,
            slot.awgI1Hex, slot.awgI2Hex, slot.awgI3Hex, slot.awgI4Hex, slot.awgI5Hex,
        ).filterNotNull() + config.dnsServers
        require(tokens.none { text -> text.any(Char::isISOControl) || '#' in text }) { "Invalid Android WARP field" }
        val profile = (DesktopWarpProfile.parse(WarpIniBuilder.build(config)) as? DesktopWarpProfileResult.Parsed)
            ?.profile ?: throw IllegalArgumentException("Invalid Android WARP profile")
        val restored = profile.withConfig(
            profile.config.copy(
                publicKey = config.publicKey,
                accountLicense = config.accountLicense,
                doHProvider = config.doHProvider,
            ),
        )
        // Reuse the bounded metadata validator before any restore is prepared.
        ru.ozero.desktop.settings.DesktopWarpProfileMetadata.encode(restored)
        return DesktopWarpProfileSlot(canonicalId, slot.name, restored)
    }

    private fun validWireGuardKey(value: String): Boolean {
        // A native WireGuard key is exactly 32 bytes in padded standard Base64.
        if (value.length != 44 || !value.endsWith("=")) return false
        val decoded = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return try {
            decoded.size == 32
        } finally {
            decoded.fill(0)
        }
    }

    private fun JSONObject.optionalText(key: String): String? =
        if (has(key) && !isNull(key)) getString(key).takeIf(String::isNotBlank) else null
}

internal class AndroidConnectionTransfer(
    val data: DesktopBackupData,
    val pausedConnectedOnlyRefresh: Boolean,
    val omittedProfiles: Int,
    val byeDpiSkipped: Int = 0,
    val omittedRoutingGroups: Int = 0,
    val routingGroupsNeedingConfirmation: Int = 0,
    val warpProfilesWithDefaultRoutes: Int = 0,
)

internal class NoPortableAndroidConnectionsException : IllegalArgumentException("No selected portable connections")
