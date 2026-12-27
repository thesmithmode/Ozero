package ru.ozero.enginescore.settings

import kotlinx.coroutines.flow.Flow
import ru.ozero.enginescore.EngineId

@Suppress("TooManyFunctions")
interface SettingsRepository {
    val settings: Flow<SettingsModel>

    suspend fun setSplitMode(mode: SplitTunnelMode)

    suspend fun setRoutingConfigJson(json: String?) = Unit

    suspend fun setIpv6Enabled(enabled: Boolean)

    suspend fun setAutoStart(enabled: Boolean)

    suspend fun confirmEngineSelection() = Unit

    suspend fun setTrafficMode(mode: TrafficMode) = Unit

    suspend fun setWarpTransport(engine: EngineId) = Unit

    suspend fun setManualEngine(engine: EngineId?)

    suspend fun setEngineAutoPriority(priority: List<EngineId>) = Unit

    suspend fun setSingboxUseByeDpiUpstream(enabled: Boolean) = Unit

    suspend fun setOperaAutoEnabled(enabled: Boolean) = Unit

    suspend fun setOperaRegion(region: String) = Unit

    suspend fun setOperaSelection(selection: String) = Unit

    suspend fun setOperaServerAddress(address: String?) = Unit

    suspend fun updateGfVpnOptions(transform: (GfVpnOptions) -> GfVpnOptions) = Unit

    suspend fun setUrnetworkEnabled(enabled: Boolean)

    suspend fun setUrnetworkJwt(jwt: String?)

    suspend fun setUrnetworkCountryCode(code: String?)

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
