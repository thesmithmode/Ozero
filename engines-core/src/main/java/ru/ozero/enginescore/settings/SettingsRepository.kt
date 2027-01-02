package ru.ozero.enginescore.settings

import kotlinx.coroutines.flow.Flow

@Suppress("TooManyFunctions")
interface SettingsRepository : EngineSettingsRepository {
    val settings: Flow<SettingsModel>

    suspend fun setSplitMode(mode: SplitTunnelMode)

    suspend fun migrateLegacySplitMode() = Unit

    suspend fun setRoutingConfigJson(json: String?) = Unit

    suspend fun setIpv6Enabled(enabled: Boolean)

    suspend fun setAutoStart(enabled: Boolean)

    suspend fun confirmEngineSelection() = Unit

    suspend fun setTrafficMode(mode: TrafficMode) = Unit

    suspend fun setByedpiWinningArgs(args: String?)

    suspend fun setByedpiDefaultAccepted(accepted: Boolean)

    suspend fun setByedpiUseUiMode(enabled: Boolean)

    suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings)

    suspend fun setCustomDnsServers(servers: List<String>)

    suspend fun setHostsMode(mode: HostsMode)

    suspend fun setHosts(hosts: List<String>)

    suspend fun setUiLocaleTag(tag: String?)

    suspend fun setAppMode(mode: AppMode)

    suspend fun setKillswitchEnabled(enabled: Boolean)

    suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean)
}
