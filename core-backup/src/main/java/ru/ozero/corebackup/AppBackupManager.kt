package ru.ozero.corebackup

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.LegacyEngineMigration
import ru.ozero.enginescore.settings.OperaServerAddress
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.enginemasque.MasqueProfile
import ru.ozero.enginemasque.MasqueProfileStore
import ru.ozero.enginemasque.MasqueTransport
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.engineurnetwork.UrnetworkProvideControlMode
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType
import ru.ozero.engineurnetwork.auth.UrnetworkDeviceIdentity
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.coroutineContext

class AppBackupManager(
    private val ozeroSettings: DataStore<Preferences>,
    private val warpSlotStore: WarpConfigSlotStore,
    private val urnetworkStore: UrnetworkConfigStore,
    private val splitRuleDao: AppSplitRuleDao,
    private val fptnStore: FptnConfigStore? = null,
    private val strategyProvider: StrategyBackupProvider? = null,
    private val urnetworkDeviceIdentity: UrnetworkDeviceIdentity? = null,
    private val masqueStore: MasqueProfileStore? = null,
    private val autoStartGateway: AutoStartGateway? = null,
    private val singboxProvider: SingboxBackupProvider? = null,
) {
    private val backupOperation = Mutex()

    suspend fun export(categories: Set<BackupCategory> = BackupCategory.ALL): AppBackupData = backupOperation.withLock {
        val prefs = ozeroSettings.data.first()
        val urnetwork = if (BackupCategory.URNETWORK in categories) exportUrnetwork() else BackupUrnetwork()
        val warpSlots =
            if (BackupCategory.WARP in categories) warpSlotStore.slots().first().map { it.toBackup() } else emptyList()
        val splitRules = if (BackupCategory.SPLIT_TUNNEL in categories) exportSplit() else emptyList()
        val strategy = if (BackupCategory.STRATEGY in categories) strategyProvider?.export() else null
        AppBackupData(
            exportedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date()),
            settings = exportSettings(prefs, categories),
            urnetwork = urnetwork,
            warpSlots = warpSlots,
            splitRules = splitRules,
            strategy = strategy,
            masque = if (BackupCategory.MASQUE in categories) exportMasque() else null,
            singbox = if (BackupCategory.SINGBOX in categories) exportSingbox(prefs) else null,
        )
    }

    private suspend fun exportSingbox(prefs: Preferences): BackupSingbox? {
        val provider = singboxProvider ?: return null
        val enabled = prefs[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] == true
        val snapshot = provider.export() ?: if (enabled) BackupSingbox("""{"groups":[],"chain":[]}""") else return null
        return BackupSingbox(JSONObject(snapshot.json).put("byeDpiUpstream", enabled).toString())
    }

    private suspend fun exportMasque(): BackupMasque? {
        val settings = masqueStore?.settings()?.first() ?: return null
        check(!settings.corrupt) { "MASQUE profile is damaged" }
        val unconfigured = settings.profile == null &&
            settings.transport == MasqueTransport.AUTO &&
            settings.autoEnabled
        if (unconfigured) return null
        return BackupMasque(settings.profile?.exportJson(), settings.transport.name, settings.autoEnabled)
    }

    private fun exportSettings(prefs: Preferences, categories: Set<BackupCategory>): BackupSettings {
        val general = BackupCategory.GENERAL_SETTINGS in categories
        val needsConfirmation = prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED] == true ||
            LegacyEngineMigration.removedSelection(
                prefs[SettingsKeys.MANUAL_ENGINE],
                prefs[SettingsKeys.ENGINE_AUTO_PRIORITY],
                prefs[SettingsKeys.OPERA_AUTO_ENABLED] == true,
            )
        return BackupSettings(
            splitMode = fromCategory(
                BackupCategory.SPLIT_TUNNEL in categories,
            ) { prefs[SettingsKeys.SPLIT_MODE] },
            ipv6Enabled = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.IPV6_ENABLED] },
            autoStart = fromCategory(general) { if (needsConfirmation) false else prefs[SettingsKeys.AUTO_START] },
            engineConfirmationRequired = true.takeIf { general && needsConfirmation },
            manualEngine = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.MANUAL_ENGINE]?.takeUnless(LegacyEngineMigration::isRemoved) },
            bydpiWinningArgs = fromCategory(
                BackupCategory.BYEDPI in categories,
            ) { prefs[SettingsKeys.BYDPI_WINNING_ARGS] },
            urnetworkEnabled = fromCategory(
                BackupCategory.URNETWORK in categories,
            ) { prefs[SettingsKeys.URNETWORK_ENABLED] },
            urnetworkJwt = fromCategory(
                BackupCategory.URNETWORK in categories,
            ) { prefs[SettingsKeys.URNETWORK_JWT] },
            customDnsServers = fromCategory(
                BackupCategory.DNS_HOSTS in categories,
            ) { prefs[SettingsKeys.CUSTOM_DNS_SERVERS] },
            hostsMode = fromCategory(
                BackupCategory.DNS_HOSTS in categories,
            ) { prefs[SettingsKeys.HOSTS_MODE] },
            hostsList = fromCategory(
                BackupCategory.DNS_HOSTS in categories,
            ) { prefs[SettingsKeys.HOSTS_LIST] },
            uiLocaleTag = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.UI_LOCALE_TAG] },
            appMode = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.APP_MODE] },
            operaRegion = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.OPERA_REGION] },
            operaSelection = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.OPERA_SELECTION] },
            operaServerAddress = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.OPERA_SERVER_ADDRESS] },
            gfVpnOptions = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.GFVPN_OPTIONS] },
            routingConfigJson = fromCategory(
                BackupCategory.SPLIT_TUNNEL in categories,
            ) { prefs[SettingsKeys.ROUTING_CONFIG_JSON] ?: "" },
            operaAutoEnabled = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.OPERA_AUTO_ENABLED] },
            engineAutoPriority = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.ENGINE_AUTO_PRIORITY]?.let(LegacyEngineMigration::cleanPriority) },
            trafficMode = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { prefs[SettingsKeys.TRAFFIC_MODE] },
            bydpiUseUiMode = fromCategory(
                BackupCategory.BYEDPI in categories,
            ) { prefs[SettingsKeys.BYDPI_USE_UI_MODE] },
            bydpiUiSettingsJson = fromCategory(
                BackupCategory.BYEDPI in categories,
            ) { prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] },
            bydpiDefaultAccepted = fromCategory(
                BackupCategory.BYEDPI in categories,
            ) { prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] },
            urnetworkCountryCode = fromCategory(
                BackupCategory.URNETWORK in categories,
            ) { prefs[SettingsKeys.URNETWORK_COUNTRY_CODE] },
            fptnToken = fromCategory(
                BackupCategory.GENERAL_SETTINGS in categories,
            ) { fptnStore?.currentConfig()?.token?.takeIf { it.isNotBlank() } },
        )
    }

    private fun <T> fromCategory(enabled: Boolean, value: () -> T?): T? = if (enabled) value() else null

    private suspend fun exportUrnetwork(): BackupUrnetwork {
        val cfg = urnetworkStore.config().first()
        return BackupUrnetwork(
            byJwt = cfg.byJwt?.takeIf { it.isNotBlank() },
            byClientJwt = cfg.byClientJwt?.takeIf { it.isNotBlank() },
            devicePubkey = cfg.devicePubkey?.takeIf { it.isNotBlank() },
            deviceSeed = urnetworkDeviceIdentity?.exportSeedForBackup()
                ?.let { Base64Text.encode(it) },
            deviceNetworkName = cfg.deviceNetworkName?.takeIf { it.isNotBlank() },
            windowType = cfg.windowType.rawValue,
            fixedIpSize = cfg.fixedIpSize,
            allowDirect = cfg.allowDirect,
            provideEnabled = true,
            provideControlMode = UrnetworkProvideControlMode.ALWAYS.rawValue,
            provideNetworkMode = cfg.provideNetworkMode.rawValue,
            selectedLocation = cfg.selectedLocation.normalized()?.let {
                BackupUrnetworkLocation(countryCode = it.countryCode, region = it.region, city = it.city)
            },
        )
    }

    private suspend fun exportSplit(): List<BackupSplitRule> =
        splitRuleDao.observeAll().first().map {
            BackupSplitRule(packageName = it.packageName, isExcluded = it.isExcluded)
        }

    suspend fun import(
        data: AppBackupData,
        categories: Set<BackupCategory> = BackupCategory.ALL,
    ): Unit = backupOperation.withLock {
        val masque = data.masque?.takeIf { BackupCategory.MASQUE in categories }
        val masqueProfile = masque?.profileJson?.let(MasqueProfile::parse)
        val masqueTransport = masque?.transport?.let(MasqueTransport::valueOf)
        val importedSettings = data.settings
        if (BackupCategory.SPLIT_TUNNEL in categories) {
            require((importedSettings.routingConfigJson?.toByteArray(Charsets.UTF_8)?.size ?: 0) <= 524288)
        }
        // Sing-box validates and stages all relationships before writing. Fail before changing
        // unrelated settings if this selected section cannot be restored on the device.
        data.singbox?.takeIf { BackupCategory.SINGBOX in categories }?.let {
            val json = JSONObject(it.json)
            val raw = if (json.has("byeDpiUpstream")) json.get("byeDpiUpstream") else false
            require(raw is Boolean) { "Invalid sing-box upstream flag" }
            val provider = requireNotNull(singboxProvider) { "Sing-box restore unavailable" }
            withContext(NonCancellable) {
                // Enable protection before restoring an upstream-dependent selection; disable only after success.
                if (raw) ozeroSettings.edit { prefs -> prefs[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = true }
                provider.restore(it)
                if (!raw) ozeroSettings.edit { prefs -> prefs[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = false }
            }
        }
        val strategy = data.strategy?.takeIf { BackupCategory.STRATEGY in categories }
        val pairedStrategy = strategy?.takeIf {
            strategyProvider != null && !hasIndependentWritesBeforeStrategy(data, categories)
        }
        val restoredAutoStart = importLocalSettings(importedSettings, categories, pairedStrategy)
        restoredAutoStart?.let { autoStartGateway?.setAutoStart(it) }
        if (BackupCategory.GENERAL_SETTINGS in categories) importFptnToken(importedSettings)
        if (BackupCategory.URNETWORK in categories) importUrnConfig(data.urnetwork)
        if (BackupCategory.WARP in categories && data.warpSlots.isNotEmpty()) {
            warpSlotStore.replaceAll(data.warpSlots.map { it.toSlot() })
        }
        if (pairedStrategy == null) strategy?.let { strategyProvider?.import(it) }
        if (BackupCategory.SPLIT_TUNNEL in categories) importSplitTunnel(data)
        if (masque != null && masqueTransport != null) {
            masqueStore?.restore(masqueProfile, masqueTransport, masque.autoEnabled)
        }
    }

    // Keep the previous restore order for categories with independent writes before Strategy.
    // A local settings/strategy pair cannot compensate those other stores or the OS gateway.
    private suspend fun hasIndependentWritesBeforeStrategy(
        data: AppBackupData,
        categories: Set<BackupCategory>,
    ): Boolean {
        if (BackupCategory.URNETWORK in categories) return true
        if (BackupCategory.WARP in categories && data.warpSlots.isNotEmpty()) return true
        if (BackupCategory.GENERAL_SETTINGS !in categories) return false
        if (fptnStore != null && !data.settings.fptnToken.isNullOrBlank()) return true
        if (autoStartGateway == null) return false

        val preview = ozeroSettings.data.first().toMutablePreferences()
        return importGeneral(preview, data.settings) != null
    }

    private suspend fun importLocalSettings(
        importedSettings: BackupSettings,
        categories: Set<BackupCategory>,
        pairedStrategy: BackupStrategy?,
    ): Boolean? {
        val provider = strategyProvider
        if (pairedStrategy == null || provider == null) {
            return importPreferences(importedSettings, categories)
        }

        coroutineContext.ensureActive()
        var restoredAutoStart: Boolean? = null
        // DataStore can finish writing before a cancelled caller receives its receipt.
        // Finish this bounded local commit as one unit once admitted.
        withContext(NonCancellable) {
            provider.importWithCommit(pairedStrategy) {
                restoredAutoStart = importPreferences(importedSettings, categories, localPair = true)
            }
        }
        return restoredAutoStart
    }

    private suspend fun importPreferences(
        importedSettings: BackupSettings,
        categories: Set<BackupCategory>,
        localPair: Boolean = false,
    ): Boolean? {
        var restoredAutoStart: Boolean? = null
        ozeroSettings.edit { prefs ->
            if (BackupCategory.GENERAL_SETTINGS in categories) {
                restoredAutoStart = importGeneral(prefs, importedSettings)
                // Recheck the gateway decision on the actual DataStore generation, not just
                // the preview. An intervening settings change must not add a side effect.
                check(!localPair || autoStartGateway == null || restoredAutoStart == null) {
                    "Settings changed during local backup restore; retry"
                }
            }
            if (BackupCategory.BYEDPI in categories) importByedpi(prefs, importedSettings)
            if (BackupCategory.URNETWORK in categories) importUrnPrefs(prefs, importedSettings)
            if (BackupCategory.DNS_HOSTS in categories) importDns(prefs, importedSettings)
        }
        return restoredAutoStart
    }

    private fun importGeneral(prefs: MutablePreferences, s: BackupSettings): Boolean? {
        s.ipv6Enabled?.let { prefs[SettingsKeys.IPV6_ENABLED] = it }
        val removedSelection = LegacyEngineMigration.removedSelection(
            s.manualEngine ?: prefs[SettingsKeys.MANUAL_ENGINE],
            s.engineAutoPriority ?: prefs[SettingsKeys.ENGINE_AUTO_PRIORITY],
            s.operaAutoEnabled ?: (prefs[SettingsKeys.OPERA_AUTO_ENABLED] == true),
        )
        if (removedSelection || s.engineConfirmationRequired == true) {
            prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED] = true
        }
        if (removedSelection) {
            prefs.remove(SettingsKeys.MANUAL_ENGINE)
        } else {
            s.manualEngine?.let { prefs[SettingsKeys.MANUAL_ENGINE] = it }
        }
        val restoredAutoStart = if (prefs[SettingsKeys.ENGINE_CONFIRMATION_REQUIRED] == true) false else s.autoStart
        restoredAutoStart?.let { prefs[SettingsKeys.AUTO_START] = it }
        s.uiLocaleTag?.let { prefs[SettingsKeys.UI_LOCALE_TAG] = it }
        s.appMode?.let { prefs[SettingsKeys.APP_MODE] = it }
        s.engineAutoPriority?.let { priority ->
            val cleaned = LegacyEngineMigration.cleanPriority(priority)
            if (cleaned == null) {
                prefs.remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
            } else {
                prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = cleaned
            }
        }
        s.trafficMode?.let { prefs[SettingsKeys.TRAFFIC_MODE] = it }
        s.operaRegion?.takeIf { it in setOf("EU", "AS", "AM") }?.let { prefs[SettingsKeys.OPERA_REGION] = it }
        s.operaSelection?.takeIf { it in setOf("first", "random", "fastest") }
            ?.let { prefs[SettingsKeys.OPERA_SELECTION] = it }
        if (s.operaRegion != null || s.operaSelection != null || s.operaServerAddress != null) {
            prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS)
            s.operaServerAddress?.takeIf(OperaServerAddress::isValid)
                ?.let { prefs[SettingsKeys.OPERA_SERVER_ADDRESS] = it }
        }
        s.operaAutoEnabled?.let { prefs[SettingsKeys.OPERA_AUTO_ENABLED] = it }
        s.gfVpnOptions?.let { prefs[SettingsKeys.GFVPN_OPTIONS] = GfVpnOptions.decode(it).encode() }
        return restoredAutoStart
    }

    private suspend fun importSplitTunnel(data: AppBackupData) {
        splitRuleDao.replaceAll(data.splitRules.map { AppSplitRule(it.packageName, it.isExcluded) })
        ozeroSettings.edit { prefs ->
            data.settings.splitMode?.let { prefs[SettingsKeys.SPLIT_MODE] = it }
            data.settings.routingConfigJson?.let { json ->
                if (json.isEmpty()) {
                    prefs.remove(SettingsKeys.ROUTING_CONFIG_JSON)
                } else {
                    prefs[SettingsKeys.ROUTING_CONFIG_JSON] = json
                }
            }
        }
    }

    private suspend fun importFptnToken(s: BackupSettings) {
        val token = s.fptnToken?.takeIf { it.isNotBlank() } ?: return
        fptnStore?.update { it.copy(token = token) }
    }

    private fun importByedpi(prefs: MutablePreferences, s: BackupSettings) {
        s.bydpiWinningArgs?.let { prefs[SettingsKeys.BYDPI_WINNING_ARGS] = it }
        s.bydpiUseUiMode?.let { prefs[SettingsKeys.BYDPI_USE_UI_MODE] = it }
        s.bydpiUiSettingsJson?.let { prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = it }
        s.bydpiDefaultAccepted?.let { prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] = it }
    }

    private fun importUrnPrefs(prefs: MutablePreferences, s: BackupSettings) {
        s.urnetworkEnabled?.let { prefs[SettingsKeys.URNETWORK_ENABLED] = it }
        s.urnetworkJwt?.let { prefs[SettingsKeys.URNETWORK_JWT] = it }
        s.urnetworkCountryCode?.let { prefs[SettingsKeys.URNETWORK_COUNTRY_CODE] = it }
    }

    private fun importDns(prefs: MutablePreferences, s: BackupSettings) {
        s.customDnsServers?.let { prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = it }
        s.hostsMode?.let { prefs[SettingsKeys.HOSTS_MODE] = it }
        s.hostsList?.let { prefs[SettingsKeys.HOSTS_LIST] = it }
    }

    private suspend fun importUrnConfig(u: BackupUrnetwork) {
        u.deviceSeed?.let { encoded ->
            runCatching { Base64Text.decode(encoded) }
                .getOrNull()
                ?.let { urnetworkDeviceIdentity?.importSeedFromBackup(it) }
        }
        urnetworkStore.update { current ->
            current.copy(
                byJwt = u.byJwt ?: current.byJwt,
                byClientJwt = u.byClientJwt ?: current.byClientJwt,
                devicePubkey = u.devicePubkey ?: current.devicePubkey,
                deviceNetworkName = u.deviceNetworkName ?: current.deviceNetworkName,
                windowType = u.windowType?.let { UrnetworkWindowType.fromRaw(it) } ?: current.windowType,
                fixedIpSize = u.fixedIpSize ?: current.fixedIpSize,
                allowDirect = u.allowDirect ?: current.allowDirect,
                provideEnabled = true,
                provideControlMode = UrnetworkProvideControlMode.ALWAYS,
                provideNetworkMode = u.provideNetworkMode?.let { UrnetworkProvideNetworkMode.fromRaw(it) }
                    ?: current.provideNetworkMode,
                selectedLocation = u.selectedLocation?.let {
                    UrnetworkLocationSelection(countryCode = it.countryCode, region = it.region, city = it.city)
                } ?: current.selectedLocation,
            )
        }
    }

    private fun WarpConfigSlot.toBackup(): BackupWarpSlot {
        val awg = config.awgParams
        return BackupWarpSlot(
            id = id,
            name = name,
            isActive = isActive,
            privateKey = config.privateKey,
            publicKey = config.publicKey,
            peerPublicKey = config.peerPublicKey,
            peerEndpoint = config.peerEndpoint,
            interfaceAddressV4 = config.interfaceAddressV4,
            interfaceAddressV6 = config.interfaceAddressV6,
            accountLicense = config.accountLicense,
            mtu = config.mtu,
            dnsServers = config.dnsServers,
            keepaliveSeconds = config.keepaliveSeconds,
            awgJc = awg.junkPacketCount,
            awgJmin = awg.junkPacketMinSize,
            awgJmax = awg.junkPacketMaxSize,
            awgS1 = awg.initPacketJunkSize,
            awgS2 = awg.responsePacketJunkSize,
            awgH1 = awg.initPacketMagicHeader,
            awgH2 = awg.responsePacketMagicHeader,
            awgH3 = awg.cookieReplyMagicHeader,
            awgH4 = awg.transportMagicHeader,
            awgS3 = awg.underloadPacketJunkSize,
            awgS4 = awg.payloadPacketJunkSize,
            awgI1 = awg.payloadPacketSizeCount1,
            awgI2 = awg.payloadPacketSizeCount2,
            awgI3 = awg.specialJunk3,
            awgI4 = awg.specialJunk4,
            awgI5 = awg.payloadPacketSizeCount3,
            awgI1Hex = awg.payloadHexI1,
            awgI2Hex = awg.payloadHexI2,
            awgI3Hex = awg.payloadHexI3,
            awgI4Hex = awg.payloadHexI4,
            awgI5Hex = awg.payloadHexI5,
        )
    }

    private fun BackupWarpSlot.toSlot(): WarpConfigSlot {
        return WarpConfigSlot(
            id = id,
            name = name,
            isActive = isActive,
            config = toConnectionWarpConfig(),
        )
    }
}
