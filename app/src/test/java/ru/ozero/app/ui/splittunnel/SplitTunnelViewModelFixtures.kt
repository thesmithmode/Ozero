package ru.ozero.app.ui.splittunnel

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.EngineId
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule

internal class SplitTunnelTestApps(apps: List<InstalledApp>) : AppListProvider {
    private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private var currentApps = apps
    var refreshCalls = 0
    override val packageChanges: Flow<Unit> = events.asSharedFlow()
    override suspend fun loadApps(): List<InstalledApp> = currentApps
    override suspend fun refreshApps(): List<InstalledApp> {
        refreshCalls += 1
        return currentApps
    }
    override suspend fun loadIcon(packageName: String): ImageBitmap? = null
}

internal class SplitTunnelTestRuleDao : AppSplitRuleDao {
    val flow = MutableStateFlow<List<AppSplitRule>>(emptyList())
    val upserts = mutableListOf<AppSplitRule>()
    val deletes = mutableListOf<String>()

    fun emit(rules: List<AppSplitRule>) {
        flow.value = rules
    }

    override suspend fun upsert(rule: AppSplitRule) {
        upserts += rule
        flow.value = flow.value.filterNot { it.packageName == rule.packageName } + rule
    }

    override fun observeAll(): Flow<List<AppSplitRule>> = flow.asStateFlow()
    override suspend fun getForMode(isExcluded: Boolean) = flow.value.filter { it.isExcluded == isExcluded }

    override suspend fun delete(packageName: String) {
        deletes += packageName
        flow.value = flow.value.filterNot { it.packageName == packageName }
    }

    override suspend fun deleteForModeAndPackages(isExcluded: Boolean, packageNames: List<String>) {
        val matching = flow.value.filter { it.isExcluded == isExcluded && it.packageName in packageNames }
        deletes += matching.map { it.packageName }
        flow.value = flow.value - matching.toSet()
    }

    override suspend fun deleteAll() {
        flow.value = emptyList()
    }
}

internal class SplitTunnelTestSettings : SettingsRepository {
    val modeUpdates = mutableListOf<SplitTunnelMode>()
    var failRoutingWrite = false
    var routingGate: CompletableDeferred<Unit>? = null
    val routingWrites = mutableListOf<String?>()
    val routingJson: String? get() = state.value.routingConfigJson
    private val state = MutableStateFlow(SettingsModel.DEFAULT)
    override val settings: Flow<SettingsModel> = state.asStateFlow()

    override suspend fun migrateLegacySplitMode() {
        if (state.value.splitMode == SplitTunnelMode.BYPASS_LAN) setSplitMode(SplitTunnelMode.ALL)
    }

    override suspend fun setSplitMode(mode: SplitTunnelMode) {
        modeUpdates += mode
        state.value = state.value.copy(splitMode = mode)
    }

    override suspend fun setRoutingConfigJson(json: String?) {
        routingWrites += json
        routingGate?.await()
        if (failRoutingWrite) throw IllegalStateException("write failed")
        emitRoutingJson(json)
    }

    fun emitRoutingJson(json: String?) {
        state.value = state.value.copy(routingConfigJson = json)
    }

    override suspend fun setIpv6Enabled(enabled: Boolean) = Unit

    override suspend fun setAutoStart(enabled: Boolean) = Unit

    override suspend fun setManualEngine(engine: EngineId?) = Unit
    override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
    override suspend fun setUrnetworkJwt(jwt: String?) = Unit
    override suspend fun setUrnetworkCountryCode(code: String?) = Unit
    override suspend fun setByedpiWinningArgs(args: String?) = Unit
    override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
    override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
    override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
    override suspend fun setCustomDnsServers(servers: List<String>) = Unit
    override suspend fun setHostsMode(mode: ru.ozero.enginescore.settings.HostsMode) = Unit
    override suspend fun setHosts(hosts: List<String>) = Unit
    override suspend fun setUiLocaleTag(tag: String?) = Unit
    override suspend fun setAppMode(mode: ru.ozero.enginescore.settings.AppMode) = Unit
    override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
    override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
}
