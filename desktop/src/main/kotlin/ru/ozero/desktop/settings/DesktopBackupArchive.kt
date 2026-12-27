package ru.ozero.desktop.settings

import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginefptn.FptnBypassMethod
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.engines.warp.UnsupportedDesktopWarpPeerException
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal enum class BackupCategory(val label: String) {
    CORE("Настройки, WARP, FPTN, sing-box и подписки"),
    MASQUE("Профиль и транспорт WARP (MASQUE)"),
    BYEDPI("Параметры и списки ByeDPI"),
    GFVPN("gfVPN v2: серверы, подписки и ключ API");

    companion object {
        // The original three sections remain the default. Private gfVPN sources are explicitly opt-in.
        val standard = setOf(CORE, MASQUE, BYEDPI)
    }
}

internal data class DesktopBackupData(
    val preferences: DesktopUserPreferences,
    val warpProfiles: List<DesktopWarpProfileSlot>,
    val singboxProfileJson: String? = null,
    val masqueProfileJson: String? = null,
    val masqueTransport: String = MasqueTransport.AUTO.name,
    val fptnToken: String? = null,
    val subscriptionGroups: List<DesktopSubscriptionGroup> = emptyList(),
    val byeDpiSettings: DesktopByeDpiSettings = DesktopByeDpiSettings(),
    val categories: Set<BackupCategory> = BackupCategory.standard,
    val localSingboxProfileJson: String? = null,
    val containsFptnTokenSection: Boolean = true,
    val containsSubscriptionSection: Boolean = true,
    val routingConfig: RoutingConfig? = null,
    val gfVpnSettings: GfVpnV2Settings? = null,
) {
    // Sanitize before validation and serialization, including credentials in unselected profiles.
    fun selectedData(): DesktopBackupData {
        require(categories.isNotEmpty())
        val core = BackupCategory.CORE in categories
        val masque = BackupCategory.MASQUE in categories
        return copy(
            preferences = if (core) preferences else DesktopUserPreferences(),
            gfVpnSettings = if (BackupCategory.GFVPN in categories) gfVpnSettings else null,
            routingConfig = if (core) routingConfig else null,
            warpProfiles = if (core) warpProfiles else emptyList(),
            singboxProfileJson = if (core) singboxProfileJson else null,
            localSingboxProfileJson = if (core) localSingboxProfileJson else null,
            subscriptionGroups = if (core) subscriptionGroups else emptyList(),
            fptnToken = if (core) fptnToken else null,
            masqueProfileJson = if (masque) masqueProfileJson else null,
            masqueTransport = if (masque) masqueTransport else MasqueTransport.AUTO.name,
            byeDpiSettings = if (BackupCategory.BYEDPI in categories) byeDpiSettings else DesktopByeDpiSettings(),
        )
    }

    override fun toString(): String =
        "DesktopBackupData(warpProfiles=${warpProfiles.size}, " +
            "hasSingboxProfile=${singboxProfileJson != null}, hasMasqueProfile=${masqueProfileJson != null}, " +
            "masqueTransport=$masqueTransport, hasFptnToken=${fptnToken != null}, " +
            "subscriptionGroups=${subscriptionGroups.size}, byeDpiHostsMode=${byeDpiSettings.hostsMode}, " +
            "byeDpiHosts=${byeDpiSettings.hosts.size})"
}

internal class DesktopBackupRollbackException(
    cause: Throwable,
    val rollbackFailureCount: Int,
) : IllegalStateException("Desktop backup restore failed and rollback was incomplete", cause)

/** Password-encrypted export for desktop preferences and WARP profiles. */
internal object DesktopBackupArchive {
    private val MAGIC = byteArrayOf('O'.code.toByte(), 'Z'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    private val random = SecureRandom()

    fun encrypt(data: DesktopBackupData, password: CharArray): ByteArray {
        validatePassword(password)
        val selected = data.selectedData()
        // Each feature declares its minimum compatible format; combined features need the highest one.
        val version = listOfNotNull(
            if (selected.categories == BackupCategory.standard) {
                LOCAL_PROFILE_VERSION
            } else {
                LOCAL_PROFILE_PARTIAL_VERSION
            },
            STANDALONE_TRANSPORT_VERSION.takeIf {
                selected.masqueProfileJson == null && selected.masqueTransport != MasqueTransport.AUTO.name
            },
            ROUTING_VERSION.takeIf { selected.routingConfig != null },
            GFVPN_VERSION.takeIf { BackupCategory.GFVPN in selected.categories },
            AUTOMATIC_SELECTION_VERSION.takeIf { selected.preferences.singboxAutoSelect },
            SINGBOX_POLICY_VERSION.takeIf {
                val p = selected.preferences
                p.singboxSelectionId != null ||
                    p.singboxAutoGroupId != null ||
                    p.singboxPinnedProfileId != null ||
                    p.singboxExcludedCountriesByGroup.isNotEmpty() ||
                    (p.lastEngineId == "singbox" && p.singboxSelectionId == null)
            },
            FPTN_SETTINGS_VERSION.takeIf {
                val p = selected.preferences
                p.fptnBypassMethod != FptnBypassMethod.DEFAULT ||
                    !p.fptnReconnectOnNetworkChange ||
                    p.fptnReconnectOnIpChange ||
                    p.fptnMaxReconnectAttempts != 5 ||
                    p.fptnReconnectPauseSeconds != 2 ||
                    !p.fptnResetServerOnDisconnect
            },
            SAVED_BYEDPI_VERSION.takeIf { selected.byeDpiSettings.savedStrategies.isNotEmpty() },
            BYEDPI_DNS_VERSION.takeIf { selected.byeDpiSettings.dnsServers.isNotEmpty() },
            WARP_METADATA_VERSION.takeIf {
                selected.warpProfiles.any { DesktopWarpProfileMetadata.hasStoredValues(it.profile) }
            },
            BYEDPI_UI_VERSION.takeIf {
                selected.byeDpiSettings.useUiMode || selected.byeDpiSettings.uiSettings != ByeDpiUiSettings.DEFAULT
            },
            URNETWORK_PROVIDE_NETWORK_VERSION.takeIf {
                selected.preferences.urNetworkProvideNetwork != UrnetworkDesktopProvideNetwork.WIFI
            },
            WARP_TRANSPORT_CHOICE_VERSION.takeIf {
                val legacyChoice = if (selected.preferences.manualEngineId == "MASQUE") "MASQUE" else "WARP"
                selected.preferences.warpTransportId != legacyChoice
            },
        ).max()
        val plaintext = encode(selected, version)
        var key: ByteArray? = null
        return try {
            require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Backup data exceeds the size limit" }
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
            val header = ByteBuffer.allocate(HEADER_BYTES)
                .put(MAGIC)
                .put(version.toByte())
                .put(salt)
                .put(nonce)
                .array()
            val derivedKey = deriveKey(password, salt)
            key = derivedKey
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derivedKey, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(header)
            val encrypted = cipher.doFinal(plaintext)
            require(header.size + encrypted.size <= MAX_ARCHIVE_BYTES) { "Backup archive exceeds the size limit" }
            header + encrypted
        } finally {
            key?.let { Arrays.fill(it, 0) }
            Arrays.fill(plaintext, 0)
        }
    }

    fun decrypt(archive: ByteArray, password: CharArray): DesktopBackupData =
        decrypt(archive, password, BackupCategory.entries.toSet())

    fun decrypt(
        archive: ByteArray,
        password: CharArray,
        requested: Set<BackupCategory>,
    ): DesktopBackupData {
        validatePassword(password)
        if (archive.size !in (HEADER_BYTES + TAG_BYTES)..MAX_ARCHIVE_BYTES) {
            throw IOException("Backup archive has an unsupported size")
        }
        val buffer = ByteBuffer.wrap(archive)
        val magic = ByteArray(MAGIC.size).also(buffer::get)
        val version = buffer.get().toInt() and 0xff
        val salt = ByteArray(SALT_BYTES).also(buffer::get)
        val nonce = ByteArray(NONCE_BYTES).also(buffer::get)
        if (!magic.contentEquals(MAGIC) || version !in FORMAT_SCHEMAS) {
            throw IOException("Backup archive format is not supported")
        }
        val header = archive.copyOfRange(0, HEADER_BYTES)
        val encrypted = archive.copyOfRange(HEADER_BYTES, archive.size)
        val key = deriveKey(password, salt)
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(encrypted)
        } catch (_: AEADBadTagException) {
            throw IOException("Backup password is incorrect or the archive was changed")
        } finally {
            Arrays.fill(key, 0)
        }
        return try {
            checkPlaintextSize(plaintext)
            decode(plaintext, version).also { decoded ->
                if (BackupCategory.BYEDPI in requested) {
                    validateByeDpiPlatform(decoded.byeDpiSettings)
                }
            }
        } finally {
            Arrays.fill(plaintext, 0)
        }
    }

    private fun checkPlaintextSize(plaintext: ByteArray) {
        if (plaintext.size > MAX_PLAINTEXT_BYTES) throw IOException("Backup data exceeds the size limit")
    }

    internal fun validateByeDpiPlatform(settings: DesktopByeDpiSettings) {
        try {
            settings.persistedJson()
        } catch (_: Exception) {
            throw IOException("Backup ByeDPI settings are invalid")
        }
    }

    fun write(path: Path, data: DesktopBackupData, password: CharArray) {
        val target = path.toAbsolutePath().normalize()
        val parent = target.parent ?: throw IOException("Backup file must have a parent directory")
        Files.createDirectories(parent)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Backup destination is not a regular file")
        }
        val archive = encrypt(data, password)
        val temporary = DesktopPrivateFiles.temporary(parent, ".ozero-backup-", ".tmp")
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(archive)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic backup replacement", unsupported)
            }
            DesktopPrivateFiles.restrictFile(target)
        } finally {
            Arrays.fill(archive, 0)
            Files.deleteIfExists(temporary)
        }
    }

    fun read(
        path: Path,
        password: CharArray,
        requested: Set<BackupCategory> = BackupCategory.entries.toSet(),
    ): DesktopBackupData {
        val source = path.toAbsolutePath().normalize()
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Backup file is not a regular file")
        }
        if (Files.size(source) > MAX_ARCHIVE_BYTES) throw IOException("Backup archive exceeds the size limit")
        val bytes = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(MAX_ARCHIVE_BYTES + 1)
        }
        if (bytes.size > MAX_ARCHIVE_BYTES) throw IOException("Backup archive exceeds the size limit")
        return try {
            decrypt(bytes, password, requested)
        } finally {
            Arrays.fill(bytes, 0)
        }
    }

    internal fun encodePreferences(preferences: DesktopUserPreferences): JSONObject {
        val preferenceJson = JSONObject()
            .put("autoConnect", preferences.autoConnect)
            .put("ipv6Enabled", preferences.ipv6Enabled)
            .put("dnsPresetId", preferences.dnsPresetId)
            .put("splitTunnelMode", preferences.splitTunnelMode.name)
            .put("desktopProxyChainEnabled", preferences.desktopProxyChainEnabled)
            .put("engineAutoPriority", preferences.engineAutoPriority.joinToString(","))
            .put("operaRegion", preferences.operaRegion)
            .put("operaSelection", preferences.operaSelection)
            .put("singboxSortByName", preferences.singboxSortByName)
            .put("urNetworkTermsAccepted", preferences.urNetworkTermsAccepted)
            .put("colorMode", preferences.colorMode.name)
        // Versions 9–11 have strict readers. Leave the implicit timeout out of ordinary backups.
        if (preferences.singboxProbeTimeoutSeconds != DesktopUserPreferences().singboxProbeTimeoutSeconds) {
            preferenceJson.put("singboxProbeTimeoutSeconds", preferences.singboxProbeTimeoutSeconds.toString())
        }
        if (preferences.singboxAutoSelect) preferenceJson.put("singboxAutoSelect", true)
        preferences.urNetworkPerformance?.let { preferenceJson.put("urNetworkPerformance", it.encode()) }
        preferences.urNetworkLocation?.let { preferenceJson.put("urNetworkLocation", it.encode()) }
        if (preferences.urNetworkProvideNetwork != UrnetworkDesktopProvideNetwork.WIFI) {
            preferenceJson.put("urNetworkProvideNetwork", preferences.urNetworkProvideNetwork.name)
        }
        preferences.languageTag?.let { preferenceJson.put("languageTag", it) }
        preferences.lastTabId?.let { preferenceJson.put("lastTabId", it) }
        preferences.lastEngineId?.let { preferenceJson.put("lastEngineId", it) }
        preferences.selectedServerId?.let { preferenceJson.put("selectedServerId", it) }
        preferences.fptnServerId?.let { preferenceJson.put("fptnServerId", it) }
        if (preferences.fptnSniDomain != DEFAULT_FPTN_SNI_DOMAIN) {
            preferenceJson.put("fptnSniDomain", preferences.fptnSniDomain)
        }
        preferences.manualEngineId?.let { preferenceJson.put("manualEngineId", it) }
        if (preferences.singboxChainProfileIds.isNotEmpty()) {
            preferenceJson.put("singboxChainProfileIds", preferences.singboxChainProfileIds.joinToString(","))
        }
        preferences.operaServerAddress?.let { preferenceJson.put("operaServerAddress", it) }
        return preferenceJson
    }

    private fun encode(data: DesktopBackupData, version: Int): ByteArray {
        require(data.warpProfiles.size <= MAX_PROFILES) { "Too many WARP profiles in backup" }
        require(data.warpProfiles.all { isProfileName(it.name) }) { "WARP profile names are invalid" }
        DesktopSubscriptionStore().validateForBackup(data.subscriptionGroups)
        data.singboxProfileJson?.let { SingboxDesktopProfile.parse(it) }
        data.localSingboxProfileJson?.let { SingboxDesktopProfile.parse(it) }
        data.fptnToken?.let(::validateFptnToken)
        val profiles = JSONArray()
        data.warpProfiles.forEach { slot ->
            profiles.put(
                JSONObject()
                    .put("id", slot.id)
                    .put("name", slot.name)
                    .put("config", slot.profile.runtimeConfig())
                    .apply {
                        if (version >= WARP_METADATA_VERSION) {
                            put("metadata", DesktopWarpProfileMetadata.encode(slot.profile))
                        }
                    },
            )
        }
        val masque = data.masqueProfileJson?.let { json ->
            MasqueProfile.parse(json)
            JSONObject().put("profileJson", json).put("transport", MasqueTransport.valueOf(data.masqueTransport).name)
        } ?: JSONObject.NULL
        // Older readers require this field. Never export obsolete credentials.
        val masterDns = JSONObject().put("configToml", "").put("resolvers", JSONArray())
        val subscriptions = encodeSubscriptionGroups(data.subscriptionGroups)
        val byeDpiSettings = data.byeDpiSettings.persistedJson().apply { remove("version") }
        return JSONObject()
            .put("version", version)
            .apply {
                if (version >= LOCAL_PROFILE_PARTIAL_VERSION) {
                    put("categories", JSONArray(data.categories.map { it.name }))
                }
                if (version >= ROUTING_VERSION) {
                    val savedRouting = data.routingConfig?.let { JSONObject(DesktopRoutingConfigJson.toJson(it)) }
                    put("routingPolicy", savedRouting ?: JSONObject.NULL)
                }
                if (version >= GFVPN_VERSION) {
                    val savedGfVpn = data.gfVpnSettings?.let { settings ->
                        DesktopGfVpnSettingsStore.encode(settings).also { DesktopGfVpnSettingsStore.decodeBackup(it) }
                    }
                    put("gfVpn", savedGfVpn ?: JSONObject.NULL)
                }
                if (version >= STANDALONE_TRANSPORT_VERSION) {
                    put("masqueTransport", MasqueTransport.valueOf(data.masqueTransport).name)
                }
            }
            .put(
                "preferences",
                encodeVersionedPreferences(data.preferences, version),
            )
            .put("warpProfiles", profiles)
            .put("singboxProfile", data.singboxProfileJson ?: JSONObject.NULL)
            .put("localSingboxProfile", data.localSingboxProfileJson ?: JSONObject.NULL)
            .put("masqueProfile", masque)
            .put("fptnToken", data.fptnToken ?: JSONObject.NULL)
            .put("masterDns", masterDns)
            .put("subscriptionGroups", subscriptions)
            .put("byeDpiSettings", byeDpiSettings)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    private fun encodeVersionedPreferences(preferences: DesktopUserPreferences, version: Int): JSONObject =
        encodePreferences(preferences).apply {
            if (version >= SINGBOX_POLICY_VERSION) {
                put("singboxSelectionId", preferences.singboxSelectionId.orEmpty())
                preferences.singboxAutoGroupId?.let { put("singboxAutoGroupId", it) }
                preferences.singboxPinnedProfileId?.let { put("singboxPinnedProfileId", it) }
                if (preferences.singboxExcludedCountriesByGroup.isNotEmpty()) {
                    put(
                        "singboxExcludedCountries",
                        encodeSingboxCountryExclusions(preferences.singboxExcludedCountriesByGroup),
                    )
                }
            }
            if (version >= WARP_TRANSPORT_CHOICE_VERSION) {
                put("warpTransportId", preferences.warpTransportId)
            }
            if (version >= FPTN_SETTINGS_VERSION) {
                put("fptnBypassMethod", preferences.fptnBypassMethod.name)
                put("fptnReconnectOnNetworkChange", preferences.fptnReconnectOnNetworkChange)
                put("fptnReconnectOnIpChange", preferences.fptnReconnectOnIpChange)
                put("fptnMaxReconnectAttempts", preferences.fptnMaxReconnectAttempts.toString())
                put("fptnReconnectPauseSeconds", preferences.fptnReconnectPauseSeconds.toString())
                put("fptnResetServerOnDisconnect", preferences.fptnResetServerOnDisconnect)
            }
        }

    private fun decode(bytes: ByteArray, archiveVersion: Int): DesktopBackupData {
        val root = try {
            JSONObject(bytes.toString(Charsets.UTF_8))
        } catch (_: JSONException) {
            throw IOException("Backup data is invalid")
        }
        val version = (root.opt("version") as? Number)?.toString()?.toIntOrNull() ?: -1
        val rootFields = root.keys().asSequence().toSet()
        val schema = FORMAT_SCHEMAS[version] ?: throw IOException("Backup data format is not supported")
        if (rootFields !in schema) throw IOException("Backup data format is not supported")
        if (version != archiveVersion) throw IOException("Backup data format is not supported")
        if (root.opt("version") !is Number) throw IOException("Backup data format is not supported")
        if (version < FORMAT_VERSION && root.optString("appMode") !in APP_MODES) {
            throw IOException("Backup data format is not supported")
        }
        if (version < FORMAT_VERSION && root.opt("appMode") !is String) {
            throw IOException("Backup data format is not supported")
        }
        val preferencesJson = root.optJSONObject("preferences")
            ?: throw IOException("Backup preferences are invalid")
        if (!PREFERENCE_FIELDS.containsAll(preferencesJson.keys().asSequence().toSet())) {
            throw IOException("Backup preferences contain unsupported fields")
        }
        val fptnFieldsPresent = preferencesJson.keys().asSequence().filter { it in FPTN_SETTINGS_FIELDS }.toSet()
        if (fptnFieldsPresent != if (version >= FPTN_SETTINGS_VERSION) FPTN_SETTINGS_FIELDS else emptySet()) {
            throw IOException("Backup preferences contain unsupported fields")
        }
        if (preferencesJson.has("warpTransportId") != (version >= WARP_TRANSPORT_CHOICE_VERSION)) {
            throw IOException("Backup preferences contain unsupported fields")
        }
        if (version < URNETWORK_PROVIDE_NETWORK_VERSION && preferencesJson.has("urNetworkProvideNetwork")) {
            throw IOException("Backup preferences contain unsupported fields")
        }
        val policyFields = setOf(
            "singboxSelectionId", "singboxAutoGroupId", "singboxPinnedProfileId", "singboxExcludedCountries",
        )
        val hasUnexpectedPolicyFields = version < SINGBOX_POLICY_VERSION && policyFields.any(preferencesJson::has)
        val missingPolicySelection = version >= SINGBOX_POLICY_VERSION && !preferencesJson.has("singboxSelectionId")
        if (hasUnexpectedPolicyFields || missingPolicySelection) {
            throw IOException("Backup preferences contain unsupported fields")
        }
        if (version < AUTOMATIC_SELECTION_VERSION && preferencesJson.has("singboxAutoSelect")) {
            throw IOException("Backup preferences contain unsupported fields")
        }
        if (version == AUTOMATIC_SELECTION_VERSION && preferencesJson.opt("singboxAutoSelect") != true) {
            throw IOException("Backup sing-box auto-select mode is invalid")
        }
        for (key in preferencesJson.keys()) {
            val value = preferencesJson.opt(key)
            if ((key in BOOLEAN_PREFERENCE_FIELDS && value !is Boolean) ||
                (key !in BOOLEAN_PREFERENCE_FIELDS && value !is String)
            ) {
                throw IOException("Backup preferences are invalid")
            }
        }
        val preferences = try {
            val removedLast = removedDesktopEngine(preferencesJson.optString("lastEngineId"))
            val priority = parseDesktopPriority(
                preferencesJson.optString("engineAutoPriority").takeIf { preferencesJson.has("engineAutoPriority") },
            )
            require(priority.valid) { "Unsupported desktop engine priority" }
            val allowAutoConnect = priority.allowsAutoConnect(
                preferencesJson.optString("manualEngineId"),
                preferencesJson.optString("lastEngineId"),
            )
            val manualEngineId = preferencesJson.optString("manualEngineId")
                .takeIf { preferencesJson.has("manualEngineId") }
                ?.let { engineId ->
                    when {
                        removedDesktopEngine(engineId) -> null
                        engineId in DESKTOP_SELECTABLE_ENGINE_IDS -> engineId
                        else -> throw IllegalArgumentException("Unsupported desktop engine")
                    }
                }
            DesktopUserPreferences(
                languageTag = preferencesJson.optString("languageTag").takeIf { preferencesJson.has("languageTag") },
                lastTabId = preferencesJson.optString("lastTabId").takeIf { preferencesJson.has("lastTabId") },
                lastEngineId = preferencesJson.optString("lastEngineId")
                    .takeIf { !removedLast && preferencesJson.has("lastEngineId") },
                selectedServerId = preferencesJson.optString("selectedServerId")
                    .takeIf { !removedLast && preferencesJson.has("selectedServerId") },
                fptnServerId = preferencesJson.optString("fptnServerId")
                    .takeIf { preferencesJson.has("fptnServerId") },
                fptnSniDomain = preferencesJson.optString("fptnSniDomain", DEFAULT_FPTN_SNI_DOMAIN),
                fptnBypassMethod = if (version >= FPTN_SETTINGS_VERSION) {
                    FptnBypassMethod.valueOf(preferencesJson.getString("fptnBypassMethod"))
                } else {
                    FptnBypassMethod.DEFAULT
                },
                fptnReconnectOnNetworkChange = preferencesJson.optBoolean("fptnReconnectOnNetworkChange", true),
                fptnReconnectOnIpChange = preferencesJson.optBoolean("fptnReconnectOnIpChange", false),
                fptnMaxReconnectAttempts = preferencesJson.optString("fptnMaxReconnectAttempts", "5").toInt(),
                fptnReconnectPauseSeconds = preferencesJson.optString("fptnReconnectPauseSeconds", "2").toInt(),
                fptnResetServerOnDisconnect = preferencesJson.optBoolean("fptnResetServerOnDisconnect", true),
                autoConnect = allowAutoConnect && preferencesJson.optBoolean("autoConnect", false),
                ipv6Enabled = preferencesJson.optBoolean("ipv6Enabled", false),
                dnsPresetId = preferencesJson.optString("dnsPresetId", "cf"),
                splitTunnelMode = runCatching {
                    DesktopSplitTunnelMode.valueOf(preferencesJson.optString("splitTunnelMode", "ALL"))
                }.getOrDefault(DesktopSplitTunnelMode.ALL),
                manualEngineId = manualEngineId,
                warpTransportId = if (version >= WARP_TRANSPORT_CHOICE_VERSION) {
                    preferencesJson.getString("warpTransportId")
                } else if (manualEngineId == "MASQUE") {
                    "MASQUE"
                } else {
                    "WARP"
                },
                engineAutoPriority = priority.order,
                desktopProxyChainEnabled = preferencesJson.optBoolean("desktopProxyChainEnabled", false),
                singboxChainProfileIds = preferencesJson.optString("singboxChainProfileIds")
                    .takeIf { preferencesJson.has("singboxChainProfileIds") }
                    ?.split(',') ?: emptyList(),
                operaRegion = preferencesJson.optString("operaRegion", "EU"),
                operaSelection = preferencesJson.optString("operaSelection", "FASTEST"),
                operaServerAddress = preferencesJson.optString("operaServerAddress")
                    .takeIf { preferencesJson.has("operaServerAddress") },
                singboxSortByName = preferencesJson.optBoolean("singboxSortByName", false),
                singboxProbeTimeoutSeconds = preferencesJson.optString("singboxProbeTimeoutSeconds", "3").toInt(),
                singboxAutoSelect = preferencesJson.optBoolean("singboxAutoSelect", false),
                singboxSelectionId = if (version >= SINGBOX_POLICY_VERSION) {
                    preferencesJson.getString("singboxSelectionId").takeUnless { it.isEmpty() }
                } else {
                    preferencesJson.optString("selectedServerId").takeIf {
                        preferencesJson.optString("lastEngineId") == "singbox" &&
                            preferencesJson.has("selectedServerId")
                    }
                },
                singboxAutoGroupId = preferencesJson.optString("singboxAutoGroupId").takeIf {
                    preferencesJson.has("singboxAutoGroupId")
                },
                singboxPinnedProfileId = preferencesJson.optString("singboxPinnedProfileId").takeIf {
                    preferencesJson.has("singboxPinnedProfileId")
                },
                singboxExcludedCountriesByGroup = decodeSingboxCountryExclusions(
                    preferencesJson.optString("singboxExcludedCountries", "{}"),
                ),
                urNetworkTermsAccepted = preferencesJson.optBoolean("urNetworkTermsAccepted", false),
                urNetworkPerformance = preferencesJson.optString("urNetworkPerformance").takeIf {
                    preferencesJson.has("urNetworkPerformance")
                }?.let(ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings::decode),
                urNetworkLocation = preferencesJson.optString("urNetworkLocation").takeIf {
                    preferencesJson.has("urNetworkLocation")
                }?.let(ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice::decode),
                urNetworkProvideNetwork = preferencesJson.optString("urNetworkProvideNetwork").takeIf {
                    preferencesJson.has("urNetworkProvideNetwork")
                }?.let(ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork::valueOf)
                    ?: UrnetworkDesktopProvideNetwork.WIFI,
                colorMode = if (preferencesJson.has("colorMode")) {
                    DesktopColorMode.valueOf(preferencesJson.getString("colorMode"))
                } else {
                    DesktopColorMode.DARK
                },
            )
        } catch (_: IllegalArgumentException) {
            throw IOException("Backup preferences are invalid")
        }
        val profileArray = root.optJSONArray("warpProfiles")
            ?: throw IOException("Backup WARP profile list is invalid")
        if (profileArray.length() > MAX_PROFILES) throw IOException("Backup has too many WARP profiles")
        val ids = mutableSetOf<String>()
        val profiles = buildList {
            for (index in 0 until profileArray.length()) {
                val item = profileArray.optJSONObject(index) ?: throw IOException("Backup WARP profile is invalid")
                val expectedFields = if (version >= WARP_METADATA_VERSION) {
                    PROFILE_FIELDS + "metadata"
                } else {
                    PROFILE_FIELDS
                }
                if (item.keys().asSequence().toSet() != expectedFields) {
                    throw IOException("Backup WARP profile format is not supported")
                }
                val id = item.optString("id")
                val name = item.optString("name")
                val config = item.optString("config")
                if (item.opt("id") !is String ||
                    item.opt("name") !is String ||
                    item.opt("config") !is String ||
                    !isUuid(id) ||
                    !ids.add(id) ||
                    !isProfileName(name) ||
                    config.toByteArray(Charsets.UTF_8).size > MAX_PROFILE_BYTES
                ) {
                    throw IOException("Backup WARP profile is invalid")
                }
                val profile = when (val result = DesktopWarpProfile.parse(config)) {
                    is DesktopWarpProfileResult.Parsed -> result.profile
                    DesktopWarpProfileResult.UnsupportedPeerConfiguration -> throw UnsupportedDesktopWarpPeerException()
                    DesktopWarpProfileResult.InvalidProfile,
                    DesktopWarpProfileResult.TooLarge -> throw IOException("Backup WARP profile is invalid")
                }
                val restored = if (version >= WARP_METADATA_VERSION) {
                    val metadata = item.optJSONObject("metadata") ?: throw IOException("Invalid WARP profile metadata")
                    DesktopWarpProfileMetadata.apply(profile, metadata)
                } else {
                    profile
                }
                add(DesktopWarpProfileSlot(id = id, name = name, profile = restored))
            }
        }
        val singboxProfileJson = when (val value = root.opt("singboxProfile")) {
            JSONObject.NULL -> null
            is String -> {
                if (value.toByteArray(Charsets.UTF_8).size > MAX_SINGBOX_PROFILE_BYTES) {
                    throw IOException("Backup sing-box profile exceeds the size limit")
                }
                try {
                    SingboxDesktopProfile.parse(value)
                } catch (_: IllegalArgumentException) {
                    throw IOException("Backup sing-box profile is invalid")
                }
                value
            }
            else -> throw IOException("Backup sing-box profile is invalid")
        }
        val masqueFields = if (version < MASQUE_FORMAT_VERSION) {
            null
        } else {
            when (val value = root.opt("masqueProfile")) {
                JSONObject.NULL -> null
                is JSONObject -> {
                    if (value.keys().asSequence().toSet() != MASQUE_FIELDS ||
                        value.opt("profileJson") !is String ||
                        value.opt("transport") !is String
                    ) {
                        throw IOException("Backup MASQUE profile is invalid")
                    }
                    try {
                        MasqueProfile.parse(value.getString("profileJson"))
                        MasqueTransport.valueOf(value.getString("transport"))
                    } catch (failure: Exception) {
                        DesktopApplicationExceptionLogging.recordCaught(
                            "Backup",
                            "Validate MASQUE backup profile",
                            failure,
                        )
                        throw IOException("Backup MASQUE profile is invalid")
                    }
                    value
                }
                else -> throw IOException("Backup MASQUE profile is invalid")
            }
        }
        val fptnToken = if (root.has("fptnToken")) {
            when (val value = root.opt("fptnToken")) {
                JSONObject.NULL -> null
                is String -> validateFptnToken(value)
                else -> throw IOException("Backup FPTN token is invalid")
            }
        } else {
            null
        }
        if (root.has("masterDns")) {
            validateLegacyMasterDnsField(root.get("masterDns"))
        }
        val subscriptionGroups = if (version < SUBSCRIPTION_FORMAT_VERSION) {
            emptyList()
        } else {
            decodeSubscriptionGroups(
                root.optJSONArray("subscriptionGroups")
                    ?: throw IOException("Backup subscription list is invalid")
            )
        }
        val byeDpiObject = root.optJSONObject("byeDpiSettings")
        val hasSavedStrategies = version == SAVED_BYEDPI_VERSION ||
            (version >= WARP_METADATA_VERSION && byeDpiObject?.has("savedStrategies") == true)
        val hasUiState = version == BYEDPI_UI_VERSION ||
            (version >= WARP_TRANSPORT_CHOICE_VERSION && byeDpiObject?.has("useUiMode") == true)
        val hasDns = version == BYEDPI_DNS_VERSION ||
            (version >= SINGBOX_POLICY_VERSION && byeDpiObject?.has("dnsServers") == true)
        if (hasUiState && !hasSavedStrategies) {
            throw IOException("Backup ByeDPI settings are invalid")
        }
        val byeDpiSettings = if (version < BYEDPI_FORMAT_VERSION) {
            DesktopByeDpiSettings()
        } else {
            decodeByeDpiSettings(
                byeDpiObject ?: throw IOException("Backup ByeDPI settings are invalid"),
                hasSavedStrategies,
                hasUiState,
                hasDns,
            )
        }
        val categories = if (version == PARTIAL_VERSION || version >= LOCAL_PROFILE_PARTIAL_VERSION) {
            val names = root.optJSONArray("categories") ?: throw IOException("Backup categories are invalid")
            val categoryNames = (0 until names.length()).map { names.opt(it) }
            val invalidCount = categoryNames.size !in 1..BackupCategory.entries.size + 1
            val invalidTypes = categoryNames.any { it !is String }
            val duplicateNames = categoryNames.distinct().size != categoryNames.size
            val unknownNames = categoryNames.any { name ->
                (name == BackupCategory.GFVPN.name && version < GFVPN_VERSION) ||
                    (name != "MASTER_DNS" && BackupCategory.entries.none { it.name == name })
            }
            val invalidShape = invalidCount || invalidTypes || duplicateNames
            if (invalidShape || unknownNames) {
                throw IOException("Backup categories are invalid")
            }
            categoryNames.mapNotNull { name -> BackupCategory.entries.firstOrNull { it.name == name } }.toSet()
                .also { if (it.isEmpty()) throw IOException("Backup categories are invalid") }
        } else {
            buildSet {
                add(BackupCategory.CORE)
                if (root.has("masqueProfile")) add(BackupCategory.MASQUE)
                if (root.has("byeDpiSettings")) add(BackupCategory.BYEDPI)
            }
        }
        if (hasSavedStrategies && BackupCategory.BYEDPI !in categories) {
            throw IOException("Missing ByeDPI category for saved strategies")
        }
        if (preferences.singboxAutoSelect && BackupCategory.CORE !in categories) {
            throw IOException("Sing-box auto-select must belong to core settings")
        }
        if (version >= WARP_TRANSPORT_CHOICE_VERSION && BackupCategory.CORE !in categories) {
            throw IOException("WARP transport must belong to core settings")
        }
        return DesktopBackupData(
            categories = categories,
            containsFptnTokenSection = root.has("fptnToken"),
            containsSubscriptionSection = root.has("subscriptionGroups"),
            gfVpnSettings = if (version >= GFVPN_VERSION) {
                if (BackupCategory.GFVPN !in categories &&
                    (version == GFVPN_VERSION || root.opt("gfVpn") != JSONObject.NULL)
                ) {
                    throw IOException("Missing gfVPN category")
                }
                when (val item = root.opt("gfVpn")) {
                    JSONObject.NULL -> null
                    is JSONObject -> DesktopGfVpnSettingsStore.decodeBackup(item)
                    else -> throw IOException("Invalid gfVPN archive section")
                }
            } else {
                null
            },
            routingConfig = if (version == ROUTING_VERSION ||
                version >= GFVPN_VERSION &&
                !root.isNull("routingPolicy")
            ) {
                if (BackupCategory.CORE !in categories) throw IOException("Routing must belong to core settings")
                val value = root.optJSONObject("routingPolicy") ?: throw IOException("Backup routing policy is invalid")
                DesktopRoutingConfigJson.fromJson(value.toString())
            } else {
                null
            },
            preferences = preferences,
            warpProfiles = profiles,
            singboxProfileJson = singboxProfileJson,
            localSingboxProfileJson = if (version >= LOCAL_PROFILE_VERSION) {
                when (val value = root.opt("localSingboxProfile")) {
                    JSONObject.NULL -> null
                    is String -> {
                        if (value.toByteArray(Charsets.UTF_8).size > MAX_SINGBOX_PROFILE_BYTES) {
                            throw IOException("Backup sing-box profile exceeds the size limit")
                        }
                        try {
                            SingboxDesktopProfile.parse(value)
                        } catch (_: IllegalArgumentException) {
                            throw IOException("Backup sing-box profile is invalid")
                        }
                        value
                    }
                    else -> throw IOException("Backup sing-box profile is invalid")
                }
            } else {
                null
            },
            masqueProfileJson = masqueFields?.getString("profileJson"),
            masqueTransport = if (version >= ROUTING_VERSION) {
                val value = root.opt("masqueTransport") as? String
                    ?: throw IOException("Backup MASQUE transport is invalid")
                when {
                    masqueFields != null && value == masqueFields.getString("transport") -> value
                    masqueFields == null && value == MasqueTransport.AUTO.name -> value
                    else -> standaloneMasqueTransport(root, categories)
                }
            } else if (version == STANDALONE_TRANSPORT_VERSION) {
                standaloneMasqueTransport(root, categories)
            } else {
                masqueFields?.getString("transport") ?: MasqueTransport.AUTO.name
            },
            fptnToken = fptnToken,
            subscriptionGroups = subscriptionGroups,
            byeDpiSettings = byeDpiSettings,
        )
    }

    private fun standaloneMasqueTransport(root: JSONObject, categories: Set<BackupCategory>): String {
        val raw = root.opt("masqueTransport") as? String
        if (!root.isNull("masqueProfile") ||
            BackupCategory.MASQUE !in categories ||
            raw !in setOf(MasqueTransport.H2.name, MasqueTransport.H3.name)
        ) {
            throw IOException("Backup standalone MASQUE transport is invalid")
        }
        return requireNotNull(raw)
    }

    private fun validateLegacyMasterDnsField(raw: Any) {
        val value = raw as? JSONObject ?: throw IOException("Backup legacy settings are invalid")
        if (value.keys().asSequence().toSet() != MASTER_DNS_FIELDS ||
            value.opt("configToml") !is String ||
            value.opt("resolvers") !is JSONArray
        ) {
            throw IOException("Backup legacy settings are invalid")
        }
        val resolvers = value.getJSONArray("resolvers")
        if ((0 until resolvers.length()).any { resolvers.opt(it) !is String }) {
            throw IOException("Backup legacy settings are invalid")
        }
    }

    private fun decodeByeDpiSettings(
        value: JSONObject,
        savedLibrary: Boolean,
        uiFormat: Boolean,
        dnsFormat: Boolean,
    ): DesktopByeDpiSettings {
        if (dnsFormat && !uiFormat) invalidByeDpiBackup()
        val fields = BYEDPI_SETTINGS_FIELDS + (if (savedLibrary) setOf("savedStrategies") else emptySet()) +
            (if (uiFormat) setOf("useUiMode", "uiSettings") else emptySet()) +
            (if (dnsFormat) setOf("dnsServers") else emptySet())
        val validTypes =
            value.opt("args") is String && value.opt("hostsMode") is String && value.opt("hosts") is JSONArray
        if (value.keys().asSequence().toSet() != fields || !validTypes) {
            invalidByeDpiBackup()
        }
        val hostsJson = value.getJSONArray("hosts")
        val hosts = (0 until hostsJson.length()).map { index ->
            hostsJson.opt(index) as? String ?: invalidByeDpiBackup()
        }
        return try {
            DesktopByeDpiSettings(
                args = value.getString("args"),
                hostsMode = DesktopByeDpiHostsMode.valueOf(value.getString("hostsMode")),
                dnsServers = if (dnsFormat) DesktopByeDpiSettings.decodeDnsServers(value) else emptyList(),
                hosts = hosts,
                savedStrategies = if (savedLibrary) {
                    DesktopSavedByeDpiStrategies.decode(value.getJSONArray("savedStrategies")).also {
                        require(uiFormat || it.isNotEmpty())
                    }
                } else {
                    emptyList()
                },
                useUiMode = if (uiFormat) {
                    requireNotNull(value.get("useUiMode") as? Boolean) { "Invalid ByeDPI UI mode" }
                } else {
                    false
                },
                uiSettings = if (uiFormat) {
                    val json = value.getJSONObject("uiSettings")
                    ByeDpiUiSettings.fromJson(json.toString()).also {
                        require(json.similar(JSONObject(it.toJson())))
                    }
                } else {
                    ByeDpiUiSettings.DEFAULT
                },
            ).also { it.portableJson() }
        } catch (_: Exception) {
            throw IOException("Backup ByeDPI settings are invalid")
        }
    }

    private fun invalidByeDpiBackup(): Nothing = throw IOException("Backup ByeDPI settings are invalid")

    private fun encodeSubscriptionGroups(groups: List<DesktopSubscriptionGroup>): JSONArray {
        val profileBytes = groups.sumOf { group ->
            group.profiles.sumOf { it.profileJson.toByteArray(Charsets.UTF_8).size.toLong() }
        }
        require(profileBytes <= MAX_BACKUP_SUBSCRIPTION_BYTES) {
            "Subscription profiles exceed the backup size limit"
        }
        val result = JSONArray()
        groups.sortedBy(DesktopSubscriptionGroup::userOrder).forEach { group ->
            val profiles = JSONArray()
            group.profiles.forEach { profile ->
                profiles.put(
                    JSONObject()
                        .put("id", profile.id)
                        .put("name", profile.name)
                        .put("profileJson", profile.profileJson),
                )
            }
            result.put(
                JSONObject()
                    .put("id", group.id)
                    .put("name", group.name)
                    .put("url", group.url)
                    .put("allowInsecureTls", group.allowInsecureTls)
                    .put("autoUpdate", group.autoUpdate)
                    .put("autoUpdateDelayMinutes", group.autoUpdateDelayMinutes)
                    .put("lastUpdated", group.lastUpdated)
                    .put("lastAttemptAt", group.lastAttemptAt)
                    .put("lastRefreshErrorCode", group.lastRefreshErrorCode ?: JSONObject.NULL)
                    .put("serverCount", group.serverCount)
                    .put("bytesUsed", group.bytesUsed)
                    .put("bytesRemaining", group.bytesRemaining)
                    .put("expiryDate", group.expiryDate)
                    .put("userOrder", group.userOrder)
                    .put("profiles", profiles),
            )
        }
        require(result.toString().toByteArray(Charsets.UTF_8).size <= MAX_BACKUP_SUBSCRIPTION_BYTES) {
            "Subscription data exceeds the backup size limit"
        }
        return result
    }

    private fun decodeSubscriptionGroups(array: JSONArray): List<DesktopSubscriptionGroup> {
        if (array.length() > DesktopSubscriptionStore.MAX_GROUPS) {
            throw IOException("Backup has too many subscription groups")
        }
        if (array.toString().toByteArray(Charsets.UTF_8).size > MAX_BACKUP_SUBSCRIPTION_BYTES) {
            throw IOException("Backup subscription data exceeds the size limit")
        }
        val groups = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: throw IOException("Backup subscription group is invalid")
                if (item.keys().asSequence().toSet() != SUBSCRIPTION_GROUP_FIELDS) {
                    throw IOException("Backup subscription group format is not supported")
                }
                val profilesJson = item.optJSONArray("profiles")
                    ?: throw IOException("Backup subscription profiles are invalid")
                if (profilesJson.length() > DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP) {
                    throw IOException("Backup has too many profiles in a subscription group")
                }
                val profiles = buildList {
                    for (profileIndex in 0 until profilesJson.length()) {
                        val profile = profilesJson.optJSONObject(profileIndex)
                            ?: throw IOException("Backup subscription profile is invalid")
                        if (profile.keys().asSequence().toSet() != SUBSCRIPTION_PROFILE_FIELDS ||
                            profile.opt("id") !is String ||
                            profile.opt("name") !is String ||
                            profile.opt("profileJson") !is String
                        ) {
                            throw IOException("Backup subscription profile format is not supported")
                        }
                        add(
                            DesktopSubscriptionProfile(
                                id = profile.getString("id"),
                                name = profile.getString("name"),
                                profileJson = profile.getString("profileJson"),
                            ),
                        )
                    }
                }
                add(
                    DesktopSubscriptionGroup(
                        id = requiredString(item, "id"),
                        name = requiredString(item, "name"),
                        url = requiredString(item, "url"),
                        allowInsecureTls = requiredBoolean(item, "allowInsecureTls"),
                        autoUpdate = requiredBoolean(item, "autoUpdate"),
                        autoUpdateDelayMinutes = requiredInt(item, "autoUpdateDelayMinutes"),
                        lastUpdated = requiredLong(item, "lastUpdated"),
                        lastAttemptAt = requiredLong(item, "lastAttemptAt"),
                        lastRefreshErrorCode = when (val value = item.opt("lastRefreshErrorCode")) {
                            JSONObject.NULL -> null
                            is String -> value
                            else -> throw IOException("Backup subscription error code is invalid")
                        },
                        serverCount = requiredInt(item, "serverCount"),
                        bytesUsed = requiredLong(item, "bytesUsed"),
                        bytesRemaining = requiredLong(item, "bytesRemaining"),
                        expiryDate = requiredLong(item, "expiryDate"),
                        userOrder = requiredInt(item, "userOrder"),
                        profiles = profiles,
                    ),
                )
            }
        }
        try {
            DesktopSubscriptionStore().validateForBackup(groups)
        } catch (_: IllegalArgumentException) {
            throw IOException("Backup subscription data is invalid")
        }
        return groups
    }

    private fun requiredString(value: JSONObject, key: String): String = value.opt(key) as? String
        ?: throw IOException("Backup subscription string is invalid")

    private fun requiredBoolean(value: JSONObject, key: String): Boolean = value.opt(key) as? Boolean
        ?: throw IOException("Backup subscription boolean is invalid")

    private fun requiredInt(value: JSONObject, key: String): Int = exactLong(value, key).let {
        if (it < Int.MIN_VALUE || it > Int.MAX_VALUE) throw IOException("Backup subscription number is invalid")
        it.toInt()
    }

    private fun requiredLong(value: JSONObject, key: String): Long = exactLong(value, key)

    private fun exactLong(value: JSONObject, key: String): Long {
        val number = value.opt(key) as? Number ?: throw IOException("Backup subscription number is invalid")
        return number.toString().toLongOrNull()
            ?: throw IOException("Backup subscription number is invalid")
    }

    private fun validateFptnToken(rawToken: String): String {
        if (rawToken.toByteArray(Charsets.UTF_8).size > MAX_FPTN_TOKEN_BYTES) {
            throw IOException("Backup FPTN token exceeds the size limit")
        }
        when (FptnDesktopTokenParser.parse(rawToken)) {
            is FptnTokenParseResult.Parsed -> return rawToken
            FptnTokenParseResult.InvalidToken,
            FptnTokenParseResult.UnsupportedScheme -> throw IOException("Backup FPTN token is invalid")
        }
    }

    private fun deriveKey(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun validatePassword(password: CharArray) {
        require(password.size in MIN_PASSWORD_CHARS..MAX_PASSWORD_CHARS) {
            "Backup password must contain 12 to 1024 characters"
        }
    }

    private fun isUuid(value: String): Boolean = runCatching {
        UUID.fromString(value).toString() == value
    }.getOrDefault(false)

    private fun isProfileName(value: String): Boolean =
        isSafeDesktopWarpProfileName(value)

    private const val LEGACY_FORMAT_VERSION = 1
    private const val MASQUE_FORMAT_VERSION = 2
    private const val EXTENDED_FORMAT_VERSION = 3
    private const val PREVIOUS_FORMAT_VERSION = 4
    private const val SUBSCRIPTION_FORMAT_VERSION = 5
    private const val BYEDPI_FORMAT_VERSION = 6
    private const val FORMAT_VERSION = 7
    private const val PARTIAL_VERSION = 8
    private const val LOCAL_PROFILE_VERSION = 9
    private const val LOCAL_PROFILE_PARTIAL_VERSION = 10
    private const val STANDALONE_TRANSPORT_VERSION = 11
    private const val ROUTING_VERSION = 12
    private const val GFVPN_VERSION = 13
    private const val AUTOMATIC_SELECTION_VERSION = 14
    private const val SAVED_BYEDPI_VERSION = 15
    private const val WARP_METADATA_VERSION = 16
    private const val BYEDPI_UI_VERSION = 17
    private const val WARP_TRANSPORT_CHOICE_VERSION = 18
    private const val URNETWORK_PROVIDE_NETWORK_VERSION = 19
    private const val FPTN_SETTINGS_VERSION = 20
    private const val BYEDPI_DNS_VERSION = 21
    private const val SINGBOX_POLICY_VERSION = 22
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8
    private const val HEADER_BYTES = 4 + 1 + SALT_BYTES + NONCE_BYTES
    private const val PBKDF2_ITERATIONS = 310_000
    private const val KEY_BITS = 256
    private const val MIN_PASSWORD_CHARS = 12
    private const val MAX_PASSWORD_CHARS = 1024
    private const val MAX_PROFILE_BYTES = 65_536
    private const val MAX_PROFILES = 50
    private const val MAX_SINGBOX_PROFILE_BYTES = 2 * 1024 * 1024
    private const val MAX_FPTN_TOKEN_BYTES = 2 * 1024 * 1024
    private const val MAX_BACKUP_SUBSCRIPTION_BYTES = 4 * 1024 * 1024
    private const val MAX_PLAINTEXT_BYTES = 6_300_000
    private const val MAX_ARCHIVE_BYTES = 6_300_128
    private val LEGACY_ROOT_FIELDS = setOf("version", "appMode", "preferences", "warpProfiles", "singboxProfile")
    private val MASQUE_ROOT_FIELDS = LEGACY_ROOT_FIELDS + "masqueProfile"
    private val FPTN_ROOT_FIELDS = MASQUE_ROOT_FIELDS + "fptnToken"
    private val MASTER_DNS_ROOT_FIELDS = MASQUE_ROOT_FIELDS + "masterDns"
    private val ROOT_FIELDS = MASQUE_ROOT_FIELDS + setOf("fptnToken", "masterDns")
    private val SUBSCRIPTION_ROOT_FIELDS = ROOT_FIELDS + "subscriptionGroups"
    private val BYEDPI_ROOT_FIELDS = SUBSCRIPTION_ROOT_FIELDS + "byeDpiSettings"

    // Each historical migration declares only its section changes. Variants for v3
    // are intentional; unknown versions and unknown/missing sections remain errors.
    private val FORMAT_SCHEMAS: Map<Int, Set<Set<String>>> = run {
        val current = BYEDPI_ROOT_FIELDS - "appMode"
        val partial = current + "categories"
        val local = current + "localSingboxProfile"
        val partialLocal = partial + "localSingboxProfile"
        val transport = partialLocal + "masqueTransport"
        val routing = transport + "routingPolicy"
        val gfVpn = routing + "gfVpn"
        mapOf(
            LEGACY_FORMAT_VERSION to setOf(LEGACY_ROOT_FIELDS),
            MASQUE_FORMAT_VERSION to setOf(MASQUE_ROOT_FIELDS),
            EXTENDED_FORMAT_VERSION to setOf(FPTN_ROOT_FIELDS, MASTER_DNS_ROOT_FIELDS),
            PREVIOUS_FORMAT_VERSION to setOf(ROOT_FIELDS),
            SUBSCRIPTION_FORMAT_VERSION to setOf(SUBSCRIPTION_ROOT_FIELDS),
            BYEDPI_FORMAT_VERSION to setOf(BYEDPI_ROOT_FIELDS),
            FORMAT_VERSION to setOf(current),
            PARTIAL_VERSION to setOf(partial),
            LOCAL_PROFILE_VERSION to setOf(local),
            LOCAL_PROFILE_PARTIAL_VERSION to setOf(partialLocal),
            STANDALONE_TRANSPORT_VERSION to setOf(transport),
            ROUTING_VERSION to setOf(routing),
            GFVPN_VERSION to setOf(gfVpn),
            AUTOMATIC_SELECTION_VERSION to setOf(gfVpn),
            SAVED_BYEDPI_VERSION to setOf(gfVpn),
            WARP_METADATA_VERSION to setOf(gfVpn),
            BYEDPI_UI_VERSION to setOf(gfVpn),
            WARP_TRANSPORT_CHOICE_VERSION to setOf(gfVpn),
            URNETWORK_PROVIDE_NETWORK_VERSION to setOf(gfVpn),
            FPTN_SETTINGS_VERSION to setOf(gfVpn),
            BYEDPI_DNS_VERSION to setOf(gfVpn),
            SINGBOX_POLICY_VERSION to setOf(gfVpn),
        )
    }
    private val BYEDPI_SETTINGS_FIELDS = setOf("args", "hostsMode", "hosts")
    private val MASQUE_FIELDS = setOf("profileJson", "transport")
    private val MASTER_DNS_FIELDS = setOf("configToml", "resolvers")
    private val SUBSCRIPTION_GROUP_FIELDS = setOf(
        "id", "name", "url", "allowInsecureTls", "autoUpdate", "autoUpdateDelayMinutes", "lastUpdated",
        "lastAttemptAt", "lastRefreshErrorCode", "serverCount", "bytesUsed", "bytesRemaining", "expiryDate",
        "userOrder", "profiles",
    )
    private val SUBSCRIPTION_PROFILE_FIELDS = setOf("id", "name", "profileJson")
    private val APP_MODES = setOf("SIMPLE", "EXPERT")
    private val FPTN_SETTINGS_FIELDS = setOf(
        "fptnBypassMethod", "fptnReconnectOnNetworkChange", "fptnReconnectOnIpChange",
        "fptnMaxReconnectAttempts", "fptnReconnectPauseSeconds", "fptnResetServerOnDisconnect",
    )
    private val PREFERENCE_FIELDS = FPTN_SETTINGS_FIELDS + setOf(
        "languageTag", "lastTabId", "lastEngineId", "selectedServerId", "fptnServerId", "fptnSniDomain", "autoConnect",
        "ipv6Enabled", "dnsPresetId",
        "splitTunnelMode", "manualEngineId", "singboxChainProfileIds", "engineAutoPriority",
        "desktopProxyChainEnabled", "operaRegion", "operaSelection", "operaServerAddress",
        "singboxSortByName", "urNetworkTermsAccepted", "colorMode", "singboxAutoSelect", "singboxProbeTimeoutSeconds",
        "urNetworkPerformance", "urNetworkLocation", "urNetworkProvideNetwork", "warpTransportId",
        "singboxSelectionId", "singboxAutoGroupId", "singboxPinnedProfileId", "singboxExcludedCountries",
    )
    private val BOOLEAN_PREFERENCE_FIELDS = setOf(
        "autoConnect", "ipv6Enabled", "desktopProxyChainEnabled", "singboxSortByName", "urNetworkTermsAccepted",
        "singboxAutoSelect", "fptnReconnectOnNetworkChange", "fptnReconnectOnIpChange",
        "fptnResetServerOnDisconnect",
    )
    private val PROFILE_FIELDS = setOf("id", "name", "config")
}
