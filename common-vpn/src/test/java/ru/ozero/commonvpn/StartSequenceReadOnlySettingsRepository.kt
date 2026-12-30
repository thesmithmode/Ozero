package ru.ozero.commonvpn

import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode

abstract class StartSequenceReadOnlySettingsRepository : SettingsRepository {
    override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
    override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
    override suspend fun setAutoStart(enabled: Boolean) = Unit
    override suspend fun setTrafficMode(mode: TrafficMode) = Unit
    override suspend fun setManualEngine(engine: EngineId?) = Unit
    override suspend fun setEngineAutoPriority(priority: List<EngineId>) = Unit
    override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
    override suspend fun setUrnetworkJwt(jwt: String?) = Unit
    override suspend fun setUrnetworkCountryCode(code: String?) = Unit
    override suspend fun setByedpiWinningArgs(args: String?) = Unit
    override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
    override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
    override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
    override suspend fun setCustomDnsServers(servers: List<String>) = Unit
    override suspend fun setHostsMode(mode: HostsMode) = Unit
    override suspend fun setHosts(hosts: List<String>) = Unit
    override suspend fun setUiLocaleTag(tag: String?) = Unit
    override suspend fun setAppMode(mode: AppMode) = Unit
    override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
    override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
}
