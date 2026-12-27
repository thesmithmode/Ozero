package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.LegacyEngineMigration
import ru.ozero.enginescore.settings.OperaServerAddress
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import javax.inject.Inject

@Suppress("TooManyFunctions")
class SettingsRepositoryImpl @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val autoStartGateway: AutoStartGateway,
) : SettingsRepository {

    override val settings: Flow<SettingsModel> =
        dataStore.data.map { prefs -> prefs.toSettingsModel() }

    override suspend fun setSplitMode(mode: SplitTunnelMode) {
        dataStore.edit { it[SettingsKeys.SPLIT_MODE] = mode.name }
    }

    override suspend fun setRoutingConfigJson(json: String?) {
        require(json == null || json.toByteArray(Charsets.UTF_8).size <= MAX_ROUTING_CONFIG_BYTES)
        dataStore.edit { prefs ->
            if (json == null) {
                prefs.remove(SettingsKeys.ROUTING_CONFIG_JSON)
            } else {
                prefs[SettingsKeys.ROUTING_CONFIG_JSON] = json
            }
        }
    }

    override suspend fun setIpv6Enabled(enabled: Boolean) {
        dataStore.edit { it[SettingsKeys.IPV6_ENABLED] = enabled }
    }

    override suspend fun setAutoStart(enabled: Boolean) {
        dataStore.edit { prefs ->
            if (enabled) prefs.confirmSelection()
            prefs[SettingsKeys.AUTO_START] = enabled
        }
        autoStartGateway.setAutoStart(enabled)
    }

    override suspend fun confirmEngineSelection() {
        dataStore.edit { it.confirmSelection() }
    }

    private fun MutablePreferences.confirmSelection() {
        remove(SettingsKeys.ENGINE_CONFIRMATION_REQUIRED)
        if (!hasRetiredSelection()) return
        remove(SettingsKeys.MANUAL_ENGINE)
        val priority = this[SettingsKeys.ENGINE_AUTO_PRIORITY] ?: return
        val cleaned = LegacyEngineMigration.cleanPriority(priority)
        if (cleaned == null) {
            remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
        } else {
            this[SettingsKeys.ENGINE_AUTO_PRIORITY] = cleaned
        }
    }

    override suspend fun setTrafficMode(mode: TrafficMode) {
        dataStore.edit { it[SettingsKeys.TRAFFIC_MODE] = mode.name }
    }

    override suspend fun setOperaAutoEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            val priority = prefs.readEngineAutoPriority()
            val next = if (enabled) {
                (priority + EngineId.OPERA).distinct()
            } else {
                priority.filterNot { it == EngineId.OPERA }
            }
            prefs[SettingsKeys.OPERA_AUTO_ENABLED] = enabled
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = next.joinToString(",") { it.name }
        }
    }

    override suspend fun setOperaRegion(region: String) {
        require(region in setOf("EU", "AS", "AM"))
        dataStore.edit { prefs ->
            if (prefs[SettingsKeys.OPERA_REGION] != region) prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS)
            prefs[SettingsKeys.OPERA_REGION] = region
        }
    }

    override suspend fun setOperaSelection(selection: String) {
        require(selection in setOf("first", "random", "fastest"))
        dataStore.edit { prefs ->
            prefs[SettingsKeys.OPERA_SELECTION] = selection
            prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS)
        }
    }

    override suspend fun setOperaServerAddress(address: String?) {
        dataStore.edit { prefs ->
            if (address == null) {
                prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS)
            } else {
                require(OperaServerAddress.isValid(address))
                prefs[SettingsKeys.OPERA_SERVER_ADDRESS] = address
            }
        }
    }

    override suspend fun updateGfVpnOptions(transform: (GfVpnOptions) -> GfVpnOptions) {
        dataStore.edit { prefs ->
            val current = GfVpnOptions.decode(prefs[SettingsKeys.GFVPN_OPTIONS])
            prefs[SettingsKeys.GFVPN_OPTIONS] = transform(current).encode()
        }
    }

    override suspend fun setWarpTransport(engine: EngineId) {
        require(engine == EngineId.WARP || engine == EngineId.MASQUE)
        dataStore.edit { it[SettingsKeys.WARP_TRANSPORT] = engine.name }
    }

    override suspend fun setManualEngine(engine: EngineId?) {
        dataStore.edit { prefs ->
            if (prefs[SettingsKeys.WARP_TRANSPORT] == null) {
                prefs[SettingsKeys.WARP_TRANSPORT] =
                    if (prefs.readManualEngine() == EngineId.MASQUE || engine == EngineId.MASQUE) {
                        EngineId.MASQUE.name
                    } else {
                        EngineId.WARP.name
                    }
            }
            if (engine == null) {
                prefs.remove(SettingsKeys.MANUAL_ENGINE)
            } else {
                prefs[SettingsKeys.MANUAL_ENGINE] = engine.name
            }
        }
    }

    override suspend fun setSingboxUseByeDpiUpstream(enabled: Boolean) {
        dataStore.edit { it[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = enabled }
    }

    override suspend fun setEngineAutoPriority(priority: List<EngineId>) {
        dataStore.edit { prefs ->
            val operaEnabled = prefs[SettingsKeys.OPERA_AUTO_ENABLED] == true
            val cleaned = priority.distinct().filter {
                !it.isStub && (it != EngineId.OPERA || operaEnabled)
            }
            if (cleaned.isEmpty()) {
                prefs.remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
            } else {
                prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = cleaned.joinToString(",") { it.name }
            }
        }
    }

    override suspend fun setUrnetworkEnabled(enabled: Boolean) {
        dataStore.edit { it[SettingsKeys.URNETWORK_ENABLED] = enabled }
    }

    override suspend fun setUrnetworkJwt(jwt: String?) {
        dataStore.edit { prefs ->
            if (jwt == null) {
                prefs.remove(SettingsKeys.URNETWORK_JWT)
            } else {
                prefs[SettingsKeys.URNETWORK_JWT] = jwt
            }
        }
    }

    override suspend fun setUrnetworkCountryCode(code: String?) {
        dataStore.edit { prefs ->
            val cleaned = code?.trim()?.uppercase()?.takeIf { it.length == 2 && it.all { ch -> ch.isLetter() } }
            if (cleaned == null) {
                prefs.remove(SettingsKeys.URNETWORK_COUNTRY_CODE)
            } else {
                prefs[SettingsKeys.URNETWORK_COUNTRY_CODE] = cleaned
            }
        }
    }

    override suspend fun setByedpiWinningArgs(args: String?) {
        dataStore.edit { prefs ->
            if (args.isNullOrBlank()) {
                prefs.remove(SettingsKeys.BYDPI_WINNING_ARGS)
            } else {
                prefs[SettingsKeys.BYDPI_WINNING_ARGS] = args
            }
        }
    }

    override suspend fun setByedpiDefaultAccepted(accepted: Boolean) {
        dataStore.edit { it[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] = accepted }
    }

    override suspend fun setByedpiUseUiMode(enabled: Boolean) {
        dataStore.edit { it[SettingsKeys.BYDPI_USE_UI_MODE] = enabled }
    }

    override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) {
        dataStore.edit { it[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = settings.toJson() }
    }

    override suspend fun setCustomDnsServers(servers: List<String>) {
        dataStore.edit { prefs ->
            val cleaned = servers
                .map { it.trim() }
                .filter { it.isNotEmpty() && isValidDnsAddress(it) }
            if (cleaned.isEmpty()) {
                prefs.remove(SettingsKeys.CUSTOM_DNS_SERVERS)
            } else {
                prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = cleaned.joinToString(",")
            }
        }
    }

    override suspend fun setHostsMode(mode: HostsMode) {
        dataStore.edit { it[SettingsKeys.HOSTS_MODE] = mode.name }
    }

    override suspend fun setHosts(hosts: List<String>) {
        dataStore.edit { prefs ->
            val cleaned = hosts
                .map { it.trim() }
                .filter { it.isNotEmpty() && isValidHostname(it) }
            if (cleaned.isEmpty()) {
                prefs.remove(SettingsKeys.HOSTS_LIST)
            } else {
                prefs[SettingsKeys.HOSTS_LIST] = cleaned.joinToString(",")
            }
        }
    }

    override suspend fun setUiLocaleTag(tag: String?) {
        dataStore.edit { prefs ->
            if (tag.isNullOrBlank()) {
                prefs.remove(SettingsKeys.UI_LOCALE_TAG)
            } else {
                prefs[SettingsKeys.UI_LOCALE_TAG] = tag
            }
        }
    }

    override suspend fun setAppMode(mode: AppMode) {
        dataStore.edit { it[SettingsKeys.APP_MODE] = mode.name }
    }

    override suspend fun setKillswitchEnabled(enabled: Boolean) {
        dataStore.edit { it[SettingsKeys.KILLSWITCH_ENABLED] = enabled }
    }

    override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) {
        dataStore.edit { it[SettingsKeys.ALWAYS_ON_BANNER_DISMISSED] = dismissed }
    }

    private fun Preferences.toSettingsModel(): SettingsModel = SettingsModel(
        splitMode = readSplitMode(),
        ipv6Enabled = this[SettingsKeys.IPV6_ENABLED] ?: SettingsModel.DEFAULT_IPV6_ENABLED,
        engineConfirmationRequired = requiresEngineConfirmation(),
        autoStart = !requiresEngineConfirmation() &&
            (this[SettingsKeys.AUTO_START] ?: SettingsModel.DEFAULT_AUTO_START),
        trafficMode = readTrafficMode(),
        manualEngine = readManualEngine(),
        warpTransport = when (this[SettingsKeys.WARP_TRANSPORT]) {
            EngineId.MASQUE.name -> EngineId.MASQUE
            EngineId.WARP.name -> EngineId.WARP
            else -> if (readManualEngine() == EngineId.MASQUE) EngineId.MASQUE else EngineId.WARP
        },
        operaRegion = this[SettingsKeys.OPERA_REGION]?.takeIf { it in setOf("EU", "AS", "AM") } ?: "EU",
        operaSelection = this[SettingsKeys.OPERA_SELECTION]
            ?.takeIf { it in setOf("first", "random", "fastest") } ?: "fastest",
        operaServerAddress = this[SettingsKeys.OPERA_SERVER_ADDRESS]
            ?.takeIf(OperaServerAddress::isValid),
        gfVpnOptions = GfVpnOptions.decode(this[SettingsKeys.GFVPN_OPTIONS]),
        routingConfigJson = this[SettingsKeys.ROUTING_CONFIG_JSON],
        engineAutoPriority = readEngineAutoPriority(),
        singboxUseByeDpiUpstream = this[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] ?: false,
        urnetworkEnabled = this[SettingsKeys.URNETWORK_ENABLED] ?: SettingsModel.DEFAULT_URNETWORK_ENABLED,
        urnetworkJwt = this[SettingsKeys.URNETWORK_JWT],
        urnetworkCountryCode = readUrnetworkCountryCode(),
        byedpiWinningArgs = this[SettingsKeys.BYDPI_WINNING_ARGS],
        byedpiDefaultAccepted = this[SettingsKeys.BYDPI_DEFAULT_ACCEPTED]
            ?: SettingsModel.DEFAULT_BYEDPI_DEFAULT_ACCEPTED,
        byedpiUseUiMode = this[SettingsKeys.BYDPI_USE_UI_MODE]
            ?: SettingsModel.DEFAULT_BYEDPI_USE_UI_MODE,
        byedpiUiSettings = ByeDpiUiSettings.fromJson(this[SettingsKeys.BYDPI_UI_SETTINGS_JSON]),
        customDnsServers = readCustomDnsServers(),
        hostsMode = readHostsMode(),
        hosts = readHosts(),
        uiLocaleTag = this[SettingsKeys.UI_LOCALE_TAG],
        appMode = readAppMode(),
        killswitchEnabled = this[SettingsKeys.KILLSWITCH_ENABLED]
            ?: SettingsModel.DEFAULT_KILLSWITCH_ENABLED,
        alwaysOnBannerDismissed = this[SettingsKeys.ALWAYS_ON_BANNER_DISMISSED]
            ?: SettingsModel.DEFAULT_ALWAYS_ON_BANNER_DISMISSED,
    )

    private fun Preferences.readCustomDnsServers(): List<String> {
        val raw = this[SettingsKeys.CUSTOM_DNS_SERVERS] ?: return SettingsModel.DEFAULT_CUSTOM_DNS_SERVERS
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() && isValidDnsAddress(it) }
    }

    private fun Preferences.readHostsMode(): HostsMode {
        val raw = this[SettingsKeys.HOSTS_MODE] ?: return SettingsModel.DEFAULT_HOSTS_MODE
        return runCatching { HostsMode.valueOf(raw) }.getOrDefault(SettingsModel.DEFAULT_HOSTS_MODE)
    }

    private fun Preferences.readHosts(): List<String> {
        val raw = this[SettingsKeys.HOSTS_LIST] ?: return SettingsModel.DEFAULT_HOSTS
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() && isValidHostname(it) }
    }

    private fun Preferences.readUrnetworkCountryCode(): String? =
        this[SettingsKeys.URNETWORK_COUNTRY_CODE]
            ?.trim()
            ?.uppercase()
            ?.takeIf { it.length == 2 && it.all { ch -> ch.isLetter() } }
            ?: SettingsModel.DEFAULT_URNETWORK_COUNTRY_CODE

    private fun Preferences.readSplitMode(): SplitTunnelMode {
        val raw = this[SettingsKeys.SPLIT_MODE] ?: return SettingsModel.DEFAULT_SPLIT_MODE
        return runCatching { SplitTunnelMode.valueOf(raw) }
            .getOrDefault(SettingsModel.DEFAULT_SPLIT_MODE)
    }

    private fun Preferences.readTrafficMode(): TrafficMode {
        val raw = this[SettingsKeys.TRAFFIC_MODE] ?: return SettingsModel.DEFAULT_TRAFFIC_MODE
        return runCatching { TrafficMode.valueOf(raw) }
            .getOrDefault(SettingsModel.DEFAULT_TRAFFIC_MODE)
    }

    private fun Preferences.readManualEngine(): EngineId? {
        val raw = this[SettingsKeys.MANUAL_ENGINE] ?: return null
        return runCatching { EngineId.valueOf(raw) }.getOrNull()
    }

    private fun Preferences.readEngineAutoPriority(): List<EngineId> {
        val operaEnabled = this[SettingsKeys.OPERA_AUTO_ENABLED] == true
        val defaults = if (operaEnabled) {
            SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY + EngineId.OPERA
        } else {
            SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY
        }
        val raw = this[SettingsKeys.ENGINE_AUTO_PRIORITY] ?: return defaults
        val parsed = raw.split(",")
            .mapNotNull { name -> runCatching { EngineId.valueOf(name.trim()) }.getOrNull() }
            .filter { !it.isStub && (it != EngineId.OPERA || operaEnabled) }
            .distinct()
        if (parsed.isEmpty()) return defaults
        val missing = EngineId.entries.filter {
            !it.isStub && it !in parsed && (it != EngineId.OPERA || operaEnabled)
        }
        return parsed + missing
    }

    private fun Preferences.readAppMode(): AppMode {
        val raw = this[SettingsKeys.APP_MODE] ?: return SettingsModel.DEFAULT_APP_MODE
        return runCatching { AppMode.valueOf(raw) }.getOrDefault(SettingsModel.DEFAULT_APP_MODE)
    }

    private companion object {
        const val MAX_ROUTING_CONFIG_BYTES = 524288
        private val HOSTNAME_REGEX = Regex("^[a-zA-Z0-9.\\-_:]+$")
        private const val IPV4_OCTET = "(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)"
        private val IPV4_REGEX = Regex("^(?:$IPV4_OCTET\\.){3}$IPV4_OCTET$")
        private val IPV6_HEX_REGEX = Regex("^[0-9a-fA-F:.]+$")

        fun isValidDnsAddress(value: String): Boolean {
            if (value.contains(',')) return false
            if (IPV4_REGEX.matches(value)) return true
            return value.contains(':') &&
                IPV6_HEX_REGEX.matches(value) &&
                "http://[$value]/".toHttpUrlOrNull() != null
        }

        fun isValidHostname(value: String): Boolean {
            if (value.length > 253) return false
            return HOSTNAME_REGEX.matches(value)
        }
    }
}
