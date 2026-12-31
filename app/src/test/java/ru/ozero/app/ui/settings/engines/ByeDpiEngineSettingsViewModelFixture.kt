package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.app.settings.ByeDpiEditorSettingsRepository
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.EngineId

@OptIn(ExperimentalCoroutinesApi::class)
abstract class ByeDpiEngineSettingsViewModelFixture {
    protected val dispatcher = StandardTestDispatcher()
    protected lateinit var repo: FakeSettingsRepository
    protected lateinit var vm: ByeDpiEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repo = FakeSettingsRepository()
        vm = ByeDpiEngineSettingsViewModel(repo)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected class FakeSettingsRepository : SettingsRepository, ByeDpiEditorSettingsRepository {
        private val state = MutableStateFlow(SettingsModel.DEFAULT)
        override val settings: Flow<SettingsModel> = state.asStateFlow()

        val byedpiUpdates = mutableListOf<String?>()
        val defaultAcceptedUpdates = mutableListOf<Boolean>()
        val dnsUpdates = mutableListOf<List<String>>()
        val useUiModeUpdates = mutableListOf<Boolean>()
        val uiSettingsUpdates = mutableListOf<ByeDpiUiSettings>()

        fun emit(model: SettingsModel) {
            state.value = model
        }

        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setManualEngine(engine: EngineId?) = Unit
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) {
            dnsUpdates += servers
            state.value = state.value.copy(customDnsServers = servers)
        }
        override suspend fun setHostsMode(mode: ru.ozero.enginescore.settings.HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit

        override suspend fun updateByeDpiEditorSettings(update: ByeDpiEditorSettingsRepository.Update) {
            byedpiUpdates += update.args
            update.defaultAccepted?.let { defaultAcceptedUpdates += it }
            update.dnsServers?.let { dnsUpdates += it }
            update.useUiMode?.let { useUiModeUpdates += it }
            update.uiSettings?.let { uiSettingsUpdates += it }
            val previous = state.value
            state.value = previous.copy(
                byedpiWinningArgs = update.args,
                byedpiDefaultAccepted = update.defaultAccepted ?: previous.byedpiDefaultAccepted,
                customDnsServers = update.dnsServers ?: previous.customDnsServers,
                byedpiUseUiMode = update.useUiMode ?: previous.byedpiUseUiMode,
                byedpiUiSettings = update.uiSettings ?: previous.byedpiUiSettings,
            )
        }

        override suspend fun setByedpiWinningArgs(args: String?) {
            byedpiUpdates += args
            state.value = state.value.copy(byedpiWinningArgs = args)
        }

        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) {
            defaultAcceptedUpdates += accepted
            state.value = state.value.copy(byedpiDefaultAccepted = accepted)
        }

        override suspend fun setByedpiUseUiMode(enabled: Boolean) {
            useUiModeUpdates += enabled
            state.value = state.value.copy(byedpiUseUiMode = enabled)
        }

        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) {
            uiSettingsUpdates += settings
            state.value = state.value.copy(byedpiUiSettings = settings)
        }
    }
}
