package ru.ozero.app.ui.strategy

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import java.io.IOException
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.settings.ByeDpiEditorSettingsRepository
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.commonnet.NetworkProfile
import ru.ozero.commonnet.NetworkProfileDetector
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginebyedpi.ByeDpiEngine
import ru.ozero.enginebyedpi.strategy.DefaultEvolutionResourcesProvider
import ru.ozero.enginebyedpi.strategy.ProbeResult
import ru.ozero.enginebyedpi.strategy.SocksProbeClient
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StrategyTestViewModelApplyTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var repo: FakeSettingsRepository
    private lateinit var usageStore: FakeUsageHistoryStore

    @TempDir lateinit var directory: File

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repo = FakeSettingsRepository()
        usageStore = FakeUsageHistoryStore()
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `onApply persists args and switches ByeDPI to CMD mode`() = runTest(dispatcher) {
        repo.emit(SettingsModel.DEFAULT.copy(byedpiUseUiMode = true))
        val vm = newVm()
        var successes = 0
        backgroundScope.launch { vm.applySuccess.collect { successes++ } }
        advanceUntilIdle()
        val command = "-Y -Ar -s5"

        vm.onApply(command)
        advanceUntilIdle()

        assertEquals(listOf<String?>(command), repo.byedpiUpdates)
        assertEquals(listOf(false), repo.byedpiUseUiModeUpdates)
        assertFalse(repo.current().byedpiUseUiMode)
        assertEquals(command, repo.current().byedpiWinningArgs)
        assertEquals(1, successes)
        val engineConfig = ByeDpiEngine().buildManualConfig(repo.current()) as EngineConfig.ByeDpi
        assertEquals(command, engineConfig.args)
    }

    @Test
    fun `onApply does not record history when CMD mode switch fails`() = runTest(dispatcher) {
        repo.failUseUiModeUpdate = true
        val vm = newVm()
        var successes = 0
        backgroundScope.launch { vm.applySuccess.collect { successes++ } }
        advanceUntilIdle()

        vm.onApply("-Y -Ar -s5")
        advanceUntilIdle()

        assertTrue(usageStore.recorded.isEmpty())
        assertEquals(0, successes)
    }

    @Test
    fun `cancelled apply does not emit a result or record history`() = runTest(dispatcher) {
        repo.cancelUpdate = true
        val vm = newVm()
        var successes = 0
        backgroundScope.launch { vm.applySuccess.collect { successes++ } }
        advanceUntilIdle()
        vm.onApply("candidate")
        advanceUntilIdle()
        assertEquals(0, successes)
        assertTrue(usageStore.recorded.isEmpty())
    }

    @Test
    fun failedSavedApplyPreservesBothSettingsAndExistingHistoryThenRetriesAtomically() = runTest(dispatcher) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val data = PreferenceDataStoreFactory.create(scope = scope) { File(directory, "settings.preferences_pb") }
        data.edit { prefs ->
            prefs[SettingsKeys.BYDPI_WINNING_ARGS] = "old-saved-value"
            prefs[SettingsKeys.BYDPI_USE_UI_MODE] = true
            prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] = false
            prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = ByeDpiUiSettings.DEFAULT.toJson()
            prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = "192.0.2.1"
        }
        val initial = data.data.first()
        var reject = true
        var writes = 0
        val storage = object : DataStore<Preferences> by data {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                data.updateData { previous ->
                    val updated = transform(previous)
                    if (reject && updated[SettingsKeys.BYDPI_USE_UI_MODE] == false) {
                        throw IOException("fixture saved selection unavailable")
                    }
                    writes++
                    updated
                }
        }
        usageStore.record("existing-history", "Previous selection")
        val expectedHistory = usageStore.recorded.toList()
        val vm = newVm(
            SettingsRepositoryImpl(storage, mockk()),
            listOf(SavedStrategy(id = "fixture", command = "new-saved-value", name = "Saved example")),
        )
        try {
            advanceUntilIdle()
            vm.onApply("new-saved-value")
            advanceUntilIdle()
            assertEquals(initial, data.data.first())
            assertEquals(0, writes)
            assertEquals(expectedHistory, usageStore.recorded)

            reject = false
            vm.onApply("new-saved-value")
            advanceUntilIdle()
            val saved = data.data.first()
            assertEquals("new-saved-value", saved[SettingsKeys.BYDPI_WINNING_ARGS])
            assertEquals(false, saved[SettingsKeys.BYDPI_USE_UI_MODE])
            assertEquals(initial[SettingsKeys.BYDPI_DEFAULT_ACCEPTED], saved[SettingsKeys.BYDPI_DEFAULT_ACCEPTED])
            assertEquals(initial[SettingsKeys.BYDPI_UI_SETTINGS_JSON], saved[SettingsKeys.BYDPI_UI_SETTINGS_JSON])
            assertEquals(initial[SettingsKeys.CUSTOM_DNS_SERVERS], saved[SettingsKeys.CUSTOM_DNS_SERVERS])
            assertEquals(1, writes)
            assertEquals(expectedHistory + ("new-saved-value" to "Saved example"), usageStore.recorded)
        } finally {
            vm.viewModelScope.cancel()
            scope.cancel()
        }
    }

    private fun newVm(
        repository: ByeDpiEditorSettingsRepository = repo,
        savedStrategies: List<SavedStrategy> = emptyList(),
    ): StrategyTestViewModel {
        val builtIns = listOf(
            DomainList(id = "test", name = "Test", domains = listOf("a.example"), isActive = true, isBuiltIn = true),
        )
        return StrategyTestViewModel(
            context = mockk(relaxed = true),
            repository = repository,
            assetSource = FakeAssetSource(),
            resultsStore = FakeResultsStore(),
            settingsStore = FakeStrategyTestSettingsStore(),
            domainListManager = DomainListManager(FakeDomainListStore(), builtIns),
            savedStrategyStore = FakeSavedStrategyStore(savedStrategies),
            byeDpiEngine = FakeByeDpiEngine(),
            probeFactory = { _, _ -> FakeProbeClient() },
            tunnelController = TunnelController(),
            evolutionResources = DefaultEvolutionResourcesProvider(
                java.nio.file.Files.createTempDirectory("apply-evres").toFile().also { it.deleteOnExit() },
            ),
            networkProfileDetector = object : NetworkProfileDetector {
                override fun current(): NetworkProfile = NetworkProfile.NONE
            },
            usageHistoryStore = usageStore,
        ).also { it.ioDispatcher = dispatcher }
    }

    private class FakeAssetSource : StrategyAssetSource {
        override fun loadStrategies(): List<String> = listOf("-strategy")
        override fun loadSites(): List<String> = listOf("a.example")
    }

    private class FakeResultsStore : StrategyResultsStore {
        override fun load(): List<StrategyResult> = emptyList()
        override fun save(results: List<StrategyResult>) = Unit
    }

    private class FakeStrategyTestSettingsStore : StrategyTestSettingsStore {
        override fun load(): StrategyTestSettings = StrategyTestSettings(evolutionMode = false)
        override fun save(settings: StrategyTestSettings) = Unit
    }

    private class FakeSavedStrategyStore(private val saved: List<SavedStrategy> = emptyList()) : SavedStrategyStore {
        override fun load(): List<SavedStrategy> = saved
        override fun save(strategies: List<SavedStrategy>) = Unit
    }

    private class FakeUsageHistoryStore : UsageHistoryStore {
        val recorded = mutableListOf<Pair<String, String?>>()
        override fun load(): List<UsageEntry> = recorded.map { (command, name) -> UsageEntry(command, name = name) }
        override fun record(command: String, name: String?): List<UsageEntry> {
            recorded.add(command to name)
            return load()
        }
    }

    private class FakeDomainListStore : DomainListStore {
        override fun load(): List<DomainList> = emptyList()
        override fun save(lists: List<DomainList>) = Unit
    }

    private class FakeProbeClient : SocksProbeClient {
        override suspend fun probe(site: String): ProbeResult =
            ProbeResult(site = site, success = true, durationMs = 1L)
    }

    private class FakeByeDpiEngine : EnginePlugin {
        override val id: EngineId = EngineId.BYEDPI
        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = false,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
        )
        private val stats = MutableStateFlow(EngineStats())
        override fun stats(): Flow<EngineStats> = stats.asStateFlow()
        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult =
            StartResult.Success(socksPort = 49_152)
        override suspend fun stop() = Unit
        override suspend fun probe(): ru.ozero.enginescore.ProbeResult =
            ru.ozero.enginescore.ProbeResult.Success(latencyMs = 0L)
    }

    private class FakeSettingsRepository : SettingsRepository, ByeDpiEditorSettingsRepository {
        private val state = MutableStateFlow(SettingsModel.DEFAULT)
        override val settings: Flow<SettingsModel> = state.asStateFlow()
        val byedpiUpdates: MutableList<String?> = mutableListOf()
        val byedpiUseUiModeUpdates: MutableList<Boolean> = mutableListOf()
        var failUseUiModeUpdate: Boolean = false
        var cancelUpdate: Boolean = false

        fun emit(model: SettingsModel) {
            state.value = model
        }

        fun current(): SettingsModel = state.value

        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setManualEngine(engine: EngineId?) = Unit
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit

        override suspend fun updateByeDpiEditorSettings(update: ByeDpiEditorSettingsRepository.Update) {
            if (cancelUpdate) throw CancellationException("cancelled")
            if (failUseUiModeUpdate && update.useUiMode != null) error("failed to switch ByeDPI mode")
            byedpiUpdates += update.args
            update.useUiMode?.let { byedpiUseUiModeUpdates += it }
            state.value = state.value.copy(
                byedpiWinningArgs = update.args,
                byedpiUseUiMode = update.useUiMode ?: state.value.byedpiUseUiMode,
            )
        }

        override suspend fun setByedpiWinningArgs(args: String?) {
            byedpiUpdates += args
            state.value = state.value.copy(byedpiWinningArgs = args)
        }

        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) {
            state.value = state.value.copy(byedpiDefaultAccepted = accepted)
        }

        override suspend fun setByedpiUseUiMode(enabled: Boolean) {
            if (failUseUiModeUpdate) error("failed to switch ByeDPI mode")
            byedpiUseUiModeUpdates += enabled
            state.value = state.value.copy(byedpiUseUiMode = enabled)
        }

        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) {
            state.value = state.value.copy(byedpiUiSettings = settings)
        }
    }
}
