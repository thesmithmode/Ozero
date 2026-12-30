package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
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

    private companion object {
        const val MAX_ROUTING_CONFIG_BYTES = 524288
    }
}
