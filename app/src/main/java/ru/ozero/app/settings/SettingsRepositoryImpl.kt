package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.EngineSettingsRepository
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.LegacyEngineMigration
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SettingsRepositoryImpl @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val autoStartGateway: AutoStartGateway,
) : SettingsRepository,
    ByeDpiEditorSettingsRepository,
    EngineSettingsRepository by DataStoreEngineSettingsRepository(dataStore) {

    override val settings: Flow<SettingsModel> =
        dataStore.data.map { prefs -> prefs.toSettingsModel() }

    override suspend fun setSplitMode(mode: SplitTunnelMode) {
        dataStore.edit { it[SettingsKeys.SPLIT_MODE] = mode.name }
    }

    override suspend fun migrateLegacySplitMode() {
        dataStore.edit { prefs ->
            if (prefs[SettingsKeys.SPLIT_MODE] == SplitTunnelMode.BYPASS_LAN.name) {
                prefs[SettingsKeys.SPLIT_MODE] = SplitTunnelMode.ALL.name
            }
        }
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

    override suspend fun setTrafficMode(mode: TrafficMode) {
        dataStore.edit { it[SettingsKeys.TRAFFIC_MODE] = mode.name }
    }

    override suspend fun setByedpiWinningArgs(args: String?) {
        dataStore.edit { it.putByeDpiWinningArgs(args) }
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
        dataStore.edit { it.putCustomDnsServers(servers) }
    }

    override suspend fun updateByeDpiEditorSettings(update: ByeDpiEditorSettingsRepository.Update) {
        dataStore.edit { prefs ->
            prefs.putByeDpiWinningArgs(update.args)
            update.defaultAccepted?.let { prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] = it }
            update.dnsServers?.let { prefs.putCustomDnsServers(it) }
            update.useUiMode?.let { prefs[SettingsKeys.BYDPI_USE_UI_MODE] = it }
            update.uiSettings?.let { prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = it.toJson() }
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

private fun MutablePreferences.putByeDpiWinningArgs(args: String?) {
    if (args.isNullOrBlank()) {
        remove(SettingsKeys.BYDPI_WINNING_ARGS)
    } else {
        this[SettingsKeys.BYDPI_WINNING_ARGS] = args
    }
}

private fun MutablePreferences.putCustomDnsServers(servers: List<String>) {
    val cleaned = servers.map { it.trim() }.filter { it.isNotEmpty() && isValidDnsAddress(it) }
    if (cleaned.isEmpty()) {
        remove(SettingsKeys.CUSTOM_DNS_SERVERS)
    } else {
        this[SettingsKeys.CUSTOM_DNS_SERVERS] = cleaned.joinToString(",")
    }
}

private fun MutablePreferences.confirmSelection() {
    remove(SettingsKeys.ENGINE_CONFIRMATION_REQUIRED)
    if (!hasRetiredSelection()) return
    this[SettingsKeys.AUTO_START] = false
    remove(SettingsKeys.MANUAL_ENGINE)
    val priority = this[SettingsKeys.ENGINE_AUTO_PRIORITY] ?: return
    val cleaned = LegacyEngineMigration.cleanPriority(priority)
    if (cleaned == null) {
        remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
    } else {
        this[SettingsKeys.ENGINE_AUTO_PRIORITY] = cleaned
    }
}
