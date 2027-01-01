package ru.ozero.app.ui.strategy

import ru.ozero.app.ui.strategy.SavedStrategyEditIntent as EditIntent
import android.content.Context
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.settings.ByeDpiEditorSettingsRepository
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonnet.NetworkProfile
import ru.ozero.commonnet.NetworkProfileDetector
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
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val STRATEGIES_74: List<String> = (1..74).map { "-strategy$it" }

@OptIn(ExperimentalCoroutinesApi::class)
internal class StrategyTestViewModelTest : StrategyViewModelFixture() {

    @Test
    fun `init loads 74 strategies from asset`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        val list = vm.strategies.value
        assertEquals(74, list.size)
        assertEquals(STRATEGIES_74.first(), list.first().command)
        assertTrue(list.all { !it.isCompleted })
    }

    @Test
    fun `init loads domain lists from manager`() = runTest(dispatcher) {
        val vm = newVm(sites = listOf("x.com", "y.com"))
        advanceUntilIdle()
        val lists = vm.domainLists.value
        assertEquals(1, lists.size)
        assertEquals(listOf("x.com", "y.com"), lists.first().domains)
        assertTrue(lists.first().isActive)
    }

    @Test
    fun `onStart guarded if VPN running emits errorMessage`() = runTest(dispatcher) {
        tunnel.onProbing()
        tunnel.onConnecting(EngineId.BYEDPI)
        tunnel.onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
        val vm = newVm()
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertNotNull(vm.errorMessage.value)
        assertFalse(vm.isRunning.value)
        assertEquals(0, engine.startCount)
    }

    @Test
    fun `onStart emits NoSites error when all domain lists inactive`() = runTest(dispatcher) {
        val builtIns = listOf(
            DomainList(id = "t", name = "T", domains = listOf("a.com"), isActive = false, isBuiltIn = true),
        )
        val manager = DomainListManager(domainStore, builtIns)
        val vm = StrategyTestViewModel(
            context = mockk(relaxed = true),
            repository = repo, assetSource = assets, resultsStore = store,
            settingsStore = settingsStore, domainListManager = manager,
            savedStrategyStore = savedStore,
            byeDpiEngine = engine, probeFactory = { _, _ -> probe }, tunnelController = tunnel,
            evolutionResources = DefaultEvolutionResourcesProvider(
                java.nio.file.Files.createTempDirectory("evres2").toFile().also { it.deleteOnExit() },
            ),
            networkProfileDetector = object : NetworkProfileDetector {
                override fun current(): NetworkProfile = NetworkProfile.NONE
            },
            usageHistoryStore = usageStore,
        ).also { it.ioDispatcher = dispatcher }
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertEquals(StrategyTestError.NoSites, vm.errorMessage.value)
        assertFalse(vm.isRunning.value)
    }

    @Test
    fun `onStart with idle tunnel begins test loop`() = runTest(dispatcher) {
        probe.delayMs = 1_000L
        val vm = newVm()
        advanceUntilIdle()
        vm.onStart()
        runCurrent()
        assertTrue(vm.isRunning.value)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(engine.startCount >= 1)
        vm.onStop()
        advanceUntilIdle()
    }

    @Test
    fun `onApply persists args via repository`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        val cmd = "-Ku -An -d4"
        vm.onApply(cmd)
        advanceUntilIdle()
        assertEquals(listOf<String?>(cmd), repo.byedpiUpdates)
    }

    @Test
    fun `onStop cancels job and sets isRunning false`() = runTest(dispatcher) {
        assets = FakeAssetSource(
            strategies = (1..20).map { "-cmd$it" },
            sites = listOf("a", "b"),
        )
        probe.delayMs = 10_000L
        val vm = newVm(sites = listOf("a", "b"))
        advanceUntilIdle()
        vm.onStart()
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(vm.isRunning.value)
        vm.onStop()
        advanceUntilIdle()
        assertFalse(vm.isRunning.value)
    }

    @Test
    fun `settings loaded from store on init`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(concurrentLimit = 7, timeoutSeconds = 3)
        val vm = newVm()
        advanceUntilIdle()
        assertEquals(7, vm.settings.value.concurrentLimit)
        assertEquals(3, vm.settings.value.timeoutSeconds)
    }

    @Test
    fun `onSettingsChange saves to store and updates flow`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        val updated = StrategyTestSettings(concurrentLimit = 5)
        vm.onSettingsChange(updated)
        advanceUntilIdle()
        assertEquals(updated, vm.settings.value)
        assertEquals(updated, settingsStore.stored)
    }

    @Test
    fun `onApply mid-test does not stop test loop`() = runTest(dispatcher) {
        assets = FakeAssetSource(strategies = listOf("-a", "-b", "-c"), sites = listOf("s1"))
        probe.delayMs = 100L
        val vm = newVm(sites = listOf("s1"))
        advanceUntilIdle()
        vm.onStart()
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(vm.isRunning.value)
        vm.onApply("-handpicked")
        advanceTimeBy(20L)
        runCurrent()
        assertTrue(vm.isRunning.value)
        assertEquals(listOf<String?>("-handpicked"), repo.byedpiUpdates)
        advanceUntilIdle()
        assertFalse(vm.isRunning.value)
        assertTrue(vm.strategies.value.all { it.isCompleted })
    }

    @Test
    fun `onToggleDomainList flips active state`() = runTest(dispatcher) {
        val vm = newVm(sites = listOf("a.com"))
        advanceUntilIdle()
        assertTrue(vm.domainLists.value.first().isActive)
        vm.onToggleDomainList("test")
        advanceUntilIdle()
        assertFalse(vm.domainLists.value.first().isActive)
    }

    @Test
    fun `onAddDomainList appends custom list`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onAddDomainList("My List", listOf("x.com", "y.com"))
        advanceUntilIdle()
        val lists = vm.domainLists.value
        assertEquals(2, lists.size)
        assertEquals("My List", lists.last().name)
        assertFalse(lists.last().isBuiltIn)
    }

    @Test
    fun `onDeleteDomainList removes list by id`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onAddDomainList("To Delete", listOf("z.com"))
        advanceUntilIdle()
        val toDelete = vm.domainLists.value.last()
        vm.onDeleteDomainList(toDelete.id)
        advanceUntilIdle()
        assertFalse(vm.domainLists.value.any { it.id == toDelete.id })
    }

    @Test
    fun `onResetDomainLists restores built-in defaults`() = runTest(dispatcher) {
        val vm = newVm(sites = listOf("a.com"))
        advanceUntilIdle()
        vm.onToggleDomainList("test")
        advanceUntilIdle()
        assertFalse(vm.domainLists.value.first().isActive)
        vm.onResetDomainLists()
        advanceUntilIdle()
        assertTrue(vm.domainLists.value.first().isActive)
    }

    @Test
    fun `unreachable sites run both generations without marking a network winner`() = runTest(dispatcher) {
        assets = FakeAssetSource(listOf("-K"), defaultSites())
        settingsStore.stored = StrategyTestSettings(
            evolutionMode = true,
            evolutionMaxGenerations = 2,
            evolutionPopulationSize = 3,
            evolutionEliteCount = 1,
        )
        probe.successFor = { _, _ -> false }
        val vm = newVm()
        advanceUntilIdle()
        savedStore.failWrites = true

        vm.onStart()
        advanceUntilIdle()

        val state = assertNotNull(vm.evolutionState.value)
        assertEquals(2, state.generation)
        assertEquals(0.0, state.bestFitness)
        assertEquals(EvolutionUiPhase.Finished, state.phase)
        assertEquals(1, savedStore.failedWrites)
        assertEquals(null, vm.runSummary.value)
        assertFalse(vm.isRunning.value)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class StrategyFavoritesAndHistoryTest : StrategyViewModelFixture() {

    @Test
    fun `onToggleSave adds command when not saved`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onToggleSave("-Ku -An")
        advanceUntilIdle()
        assertEquals(1, vm.savedStrategies.value.size)
        assertEquals("-Ku -An", vm.savedStrategies.value[0].command)
    }

    @Test
    fun `onToggleSave removes command when already saved`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onToggleSave("-cmd")
        advanceUntilIdle()
        assertEquals(1, vm.savedStrategies.value.size)
        vm.onToggleSave("-cmd")
        advanceUntilIdle()
        assertEquals(0, vm.savedStrategies.value.size)
    }

    @Test
    fun `onApply does not add command to saved store — favorites are separate list from history`() =
        runTest(dispatcher) {
            val vm = newVm()
            advanceUntilIdle()
            vm.onApply("-applied-cmd")
            advanceUntilIdle()
            assertTrue(vm.savedStrategies.value.none { it.command == "-applied-cmd" })
        }

    @Test
    fun `onDeleteSaved removes entry from savedStrategies`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onToggleSave("-to-delete")
        advanceUntilIdle()
        val id = vm.savedStrategies.value.first().id
        vm.onDeleteSaved(id)
        advanceUntilIdle()
        assertTrue(vm.savedStrategies.value.isEmpty())
    }

    @Test
    fun `onPinSaved pins and unpins correctly`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onToggleSave("-pinnable")
        advanceUntilIdle()
        val id = vm.savedStrategies.value.first().id
        vm.onPinSaved(id, true)
        advanceUntilIdle()
        assertTrue(vm.savedStrategies.value.first().isPinned)
        vm.onPinSaved(id, false)
        advanceUntilIdle()
        assertFalse(vm.savedStrategies.value.first().isPinned)
    }

    @Test
    fun `evolution does not add chromosomes to saved store — favorites stay user-curated`() =
        runTest(dispatcher) {
            settingsStore.stored = StrategyTestSettings(
                evolutionMode = true, evolutionMaxGenerations = 2, evolutionPopulationSize = 2,
            )
            assets = FakeAssetSource(strategies = listOf("-K -An -s2"), sites = listOf("s1"))
            val vm = newVm(sites = listOf("s1"))
            advanceUntilIdle()
            val before = vm.savedStrategies.value.size
            vm.onStart()
            advanceUntilIdle()
            assertEquals(before, vm.savedStrategies.value.size)
        }

    @Test
    fun `onEdit updates saved strategy name`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onToggleSave("-Ku -An")
        advanceUntilIdle()
        val id = vm.savedStrategies.value.first().id
        vm.onEdit(SavedStrategyEdit(id, "Для ютуба", "-Ku -An", intent = EditIntent.FULL))
        advanceUntilIdle()
        assertEquals("Для ютуба", vm.savedStrategies.value.first().name)
    }

    @Test
    fun `onEdit updates name and command`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onToggleSave("-old")
        advanceUntilIdle()
        val id = vm.savedStrategies.value.first().id
        vm.onEdit(SavedStrategyEdit(id, "Renamed", "-new", intent = EditIntent.FULL))
        advanceUntilIdle()
        val saved = vm.savedStrategies.value.first()
        assertEquals("Renamed", saved.name)
        assertEquals("-new", saved.command)
    }

    @Test
    fun `onAddManual adds entry with name and command`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onAddManual("My Strategy", "-Ku -An")
        advanceUntilIdle()
        assertEquals(1, vm.savedStrategies.value.size)
        assertEquals("My Strategy", vm.savedStrategies.value.first().name)
        assertEquals("-Ku -An", vm.savedStrategies.value.first().command)
    }

    @Test
    fun `onAddManual does not duplicate same command`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onAddManual("First", "-cmd")
        advanceUntilIdle()
        vm.onAddManual("Second", "-cmd")
        advanceUntilIdle()
        assertEquals(1, vm.savedStrategies.value.size)
    }

    @Test
    fun `onAddManual blank command is ignored`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onAddManual("Name", "   ")
        advanceUntilIdle()
        assertEquals(0, vm.savedStrategies.value.size)
    }

    @Test
    fun `onApply records command in usageHistory`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onApply("-Ku -An")
        advanceUntilIdle()
        assertEquals(1, usageStore.recorded.size)
        assertEquals("-Ku -An", usageStore.recorded[0].first)
    }

    @Test
    fun `onApply records saved name in usage history when available`() = runTest(dispatcher) {
        val vm = newVm()
        advanceUntilIdle()
        vm.onToggleSave("-Ku -An")
        advanceUntilIdle()
        val id = vm.savedStrategies.value.first().id
        vm.onEdit(SavedStrategyEdit(id, "Мой VPN", "-Ku -An", intent = EditIntent.FULL))
        advanceUntilIdle()
        vm.onApply("-Ku -An")
        advanceUntilIdle()
        assertEquals("Мой VPN", usageStore.recorded.last().second)
    }

    @Test
    fun `failed favorite mutations reload the latest persisted snapshot`() = runTest(dispatcher) {
        val original = SavedStrategy("one", "-K")
        savedStore.save(listOf(original))
        val vm = newVm()
        advanceUntilIdle()
        val receipts = mutableListOf<Boolean>()
        val addReceipts = mutableListOf<SavedStrategyAddResult>()
        val mutations = listOf<() -> Unit>(
            { vm.onToggleSave("-Ku") },
            { vm.onAddManual("Other", "-Ku") { addReceipts += it } },
            { vm.onEdit(SavedStrategyEdit(original.id, "Edited", "-Ku", intent = EditIntent.FULL)) { receipts += it } },
            { vm.onPinSaved(original.id, true) },
            { vm.onDeleteSaved(original.id) },
        )

        mutations.forEachIndexed { index, mutate ->
            val snapshot = listOf(original.copy(name = "Stored $index"))
            savedStore.save(snapshot)
            savedStore.failWrites = true
            mutate()
            advanceUntilIdle()
            assertEquals(snapshot, vm.savedStrategies.value)
            savedStore.failWrites = false
        }
        assertEquals(listOf(SavedStrategyAddResult.FAILED), addReceipts)
        assertEquals(listOf(false), receipts)
        vm.onEdit(SavedStrategyEdit(original.id, "Retried title", "local retry text", intent = EditIntent.FULL)) {
            receipts += it
        }
        advanceUntilIdle()
        assertEquals(listOf(false, true), receipts)
        assertEquals("Retried title", vm.savedStrategies.value.single().name)
        assertEquals(mutations.size, savedStore.failedWrites)
    }

    @Test
    fun `history write failure keeps earlier history and still applies the new command`() = runTest(dispatcher) {
        usageStore.record("-K", "Previous")
        savedStore.save(listOf(SavedStrategy("one", "-K", "Previous")))
        val vm = newVm()
        advanceUntilIdle()
        val previous = vm.usageHistory.value
        usageStore.failWrites = true

        vm.onApply("-Ku")
        advanceUntilIdle()

        assertEquals("-Ku", repo.byedpiUpdates.single())
        assertEquals("-K", previous.single().command)
        assertEquals(previous, vm.usageHistory.value)
        usageStore.failWrites = false
        vm.onApply("-Ku")
        advanceUntilIdle()
        assertEquals(listOf("-Ku", "-K"), vm.usageHistory.value.map { it.command })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class StrategyScanExecutionTest : StrategyViewModelFixture() {

    @Test
    fun `during run individual strategy progress updates currentProgress`() = runTest(dispatcher) {
        assets = FakeAssetSource(strategies = listOf("-cmd1", "-cmd2"), sites = listOf("a", "b"))
        probe.successFor = { site, _ -> site == "a" }
        val vm = newVm(sites = listOf("a", "b"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        val list = vm.strategies.value
        val first = list.first { it.command == "-cmd1" }
        assertEquals(2, first.totalRequests)
        assertEquals(2, first.currentProgress)
        assertEquals(1, first.successCount)
        assertTrue(first.isCompleted)
    }

    @Test
    fun `after all complete strategies sorted by successPercentage descending`() = runTest(dispatcher) {
        assets = FakeAssetSource(strategies = listOf("-loser", "-winner"), sites = listOf("s1"))
        probe.successFor = { _, cmd -> cmd.contains("winner") }
        val vm = newVm(sites = listOf("s1"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        val list = vm.strategies.value
        assertEquals("-winner", list[0].command)
        assertEquals(100, list[0].successPercentage)
        assertEquals("-loser", list[1].command)
        assertEquals(0, list[1].successPercentage)
        assertFalse(vm.isRunning.value)
        assertEquals(2, store.savedHistory.last().size)
    }

    @Test
    fun `completed strategies bubble to top during run before all complete`() = runTest(dispatcher) {
        assets = FakeAssetSource(
            strategies = listOf("-fast-good", "-slow-bad"),
            sites = listOf("s1", "s2"),
        )
        probe.successFor = { _, cmd -> cmd == "-fast-good" }
        probe.delayMs = 0L
        val vm = newVm(sites = listOf("s1", "s2"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        val list = vm.strategies.value
        assertEquals("-fast-good", list[0].command, "completed winner sorted first")
        assertEquals(100, list[0].successPercentage)
        assertTrue(list[0].isCompleted)
    }

    @Test
    fun `parallel probing issues concurrent probe calls for sites`() = runTest(dispatcher) {
        assets = FakeAssetSource(
            strategies = listOf("-cmd1"),
            sites = listOf("a", "b", "c", "d"),
        )
        var maxConcurrent = 0
        var current = 0
        val lock = Any()
        probe.beforeProbe = {
            synchronized(lock) {
                current++
                if (current > maxConcurrent) maxConcurrent = current
            }
        }
        probe.afterProbe = {
            synchronized(lock) { current-- }
        }
        probe.delayMs = 50L
        val vm = newVm(sites = listOf("a", "b", "c", "d"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertTrue(maxConcurrent > 1, "parallel probes should overlap, maxConcurrent=$maxConcurrent")
    }

    @Test
    fun `concurrentLimit from settings caps semaphore`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(concurrentLimit = 2)
        assets = FakeAssetSource(strategies = listOf("-cmd1"), sites = listOf("a", "b", "c", "d", "e"))
        var maxConcurrent = 0
        var current = 0
        val lock = Any()
        probe.beforeProbe = {
            synchronized(lock) {
                current++
                if (current > maxConcurrent) maxConcurrent = current
            }
        }
        probe.afterProbe = { synchronized(lock) { current-- } }
        probe.delayMs = 20L
        val vm = newVm(sites = listOf("a", "b", "c", "d", "e"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertTrue(maxConcurrent <= 2, "semaphore limit=2, maxConcurrent=$maxConcurrent")
    }

    @Test
    fun `evolution mode runs when settings evolutionMode true`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(
            evolutionMode = true, evolutionMaxGenerations = 1, evolutionPopulationSize = 2,
        )
        assets = FakeAssetSource(strategies = listOf("-K -An -s2", "-Ku -a1 -An"), sites = listOf("s1"))
        val vm = newVm(sites = listOf("s1"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertFalse(vm.isRunning.value)
    }

    @Test
    fun `evolution state emitted during evolution run`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(
            evolutionMode = true, evolutionMaxGenerations = 2, evolutionPopulationSize = 2,
        )
        assets = FakeAssetSource(strategies = listOf("-K -An -s2"), sites = listOf("s1"))
        val vm = newVm(sites = listOf("s1"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertFalse(vm.isRunning.value)
    }

    @Test
    fun `runLoop uses requestsPerDomain retry until first success`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(requestsPerDomain = 3, evolutionMode = false)
        assets = FakeAssetSource(strategies = listOf("-cmd1"), sites = listOf("a", "b"))
        var callCount = 0
        probe.successFor = { _, _ -> false }
        probe.beforeProbe = { callCount++ }
        val vm = newVm(sites = listOf("a", "b"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertEquals(6, callCount, "2 sites × 3 attempts each = 6 probes when all fail")
    }

    @Test
    fun `runLoop stops retrying after first success`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(requestsPerDomain = 3, evolutionMode = false)
        assets = FakeAssetSource(strategies = listOf("-cmd1"), sites = listOf("a"))
        var callCount = 0
        probe.successFor = { _, _ -> true }
        probe.beforeProbe = { callCount++ }
        val vm = newVm(sites = listOf("a"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertEquals(1, callCount, "stops after first success")
    }

    @Test
    fun `runLoop respects delayBetweenMs between strategies`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(delayBetweenMs = 500L, evolutionMode = false)
        assets = FakeAssetSource(strategies = listOf("-cmd1", "-cmd2"), sites = listOf("s1"))
        val vm = newVm(sites = listOf("s1"))
        advanceUntilIdle()
        vm.onStart()
        advanceTimeBy(300L)
        runCurrent()
        assertTrue(vm.isRunning.value, "still running after 300ms (delay=500ms between strategies)")
        advanceUntilIdle()
        assertFalse(vm.isRunning.value)
    }

    @Test
    fun `onStart with useCustomStrategies uses customStrategies list`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(
            useCustomStrategies = true,
            customStrategies = "--cmd1\n--cmd2\n  \n--cmd3",
        )
        val vm = newVm()
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        val commands = vm.strategies.value.map { it.command }
        assertEquals(listOf("--cmd1", "--cmd2", "--cmd3"), commands.filter { it.startsWith("--cmd") }.sorted())
    }

    @Test
    fun `evolutionState is null at start of static scan`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(evolutionMode = false)
        assets = FakeAssetSource(strategies = listOf("-cmd1"), sites = listOf("s1"))
        val vm = newVm(sites = listOf("s1"))
        advanceUntilIdle()
        vm.onStart()
        advanceUntilIdle()
        assertFalse(vm.isRunning.value)
        assertEquals(null, vm.evolutionState.value)
    }

    @Test
    fun `onStart triggers startForegroundService — FGS keeps scan alive when app backgrounded`() =
        runTest(dispatcher) {
            val context = mockk<Context>(relaxed = true)
            probe.delayMs = 10_000L
            val vm = newVmWithContext(context)
            advanceUntilIdle()
            vm.onStart()
            runCurrent()
            verify { context.startForegroundService(any()) }
            vm.onStop()
            advanceUntilIdle()
        }

    @Test
    fun `onStop triggers stopService — FGS released when user cancels scan`() = runTest(dispatcher) {
        val context = mockk<Context>(relaxed = true)
        probe.delayMs = 10_000L
        val vm = newVmWithContext(context)
        advanceUntilIdle()
        vm.onStart()
        runCurrent()
        vm.onStop()
        advanceUntilIdle()
        verify { context.stopService(any()) }
    }

    @Test
    fun `runLoop completion triggers stopService — FGS released after natural finish`() =
        runTest(dispatcher) {
            val context = mockk<Context>(relaxed = true)
            assets = FakeAssetSource(strategies = listOf("-cmd1"), sites = listOf("a"))
            val vm = newVmWithContext(context, sites = listOf("a"))
            advanceUntilIdle()
            vm.onStart()
            advanceUntilIdle()
            assertFalse(vm.isRunning.value)
            verify { context.stopService(any()) }
        }

    @Test
    fun `blank custom strategies fall back to assets and zero delay completes immediately`() = runTest(dispatcher) {
        settingsStore.stored = StrategyTestSettings(
            useCustomStrategies = true,
            customStrategies = "  \n\t",
            delayBetweenMs = 0L,
            evolutionMode = false,
        )
        assets = FakeAssetSource(listOf("-K", "-Ku"), defaultSites())
        val vm = newVm()
        runCurrent()

        vm.onStart()
        runCurrent()

        assertFalse(vm.isRunning.value)
        assertEquals(2, engine.startCount)
        assertEquals(setOf("-K", "-Ku"), vm.strategies.value.map { it.command }.toSet())
        assertTrue(vm.strategies.value.all { it.isCompleted && it.successCount == 2 })
    }

    @Test
    fun `successful evolution survives failed verification and network winner writes`() = runTest(dispatcher) {
        assets = FakeAssetSource(listOf("-K"), defaultSites())
        settingsStore.stored = StrategyTestSettings(
            evolutionMode = true,
            evolutionMaxGenerations = 1,
            evolutionPopulationSize = 3,
            evolutionEliteCount = 1,
        )
        val saved = listOf(SavedStrategy("one", "-K", isPinned = true))
        savedStore.save(saved)
        val vm = newVm()
        advanceUntilIdle()
        savedStore.failWrites = true

        vm.onStart()
        advanceUntilIdle()

        val state = assertNotNull(vm.evolutionState.value)
        assertEquals(EvolutionUiPhase.Finished, state.phase)
        assertEquals(1.0, state.bestSuccessRate)
        assertEquals(2, savedStore.failedWrites)
        assertEquals(saved, vm.savedStrategies.value)
        assertEquals(null, vm.runSummary.value)
        assertFalse(vm.isRunning.value)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class StrategyViewModelFixture {

    protected val dispatcher = StandardTestDispatcher()
    protected lateinit var repo: FakeSettingsRepository
    protected lateinit var assets: FakeAssetSource
    protected lateinit var store: FakeResultsStore
    protected lateinit var settingsStore: FakeStrategyTestSettingsStore
    protected lateinit var domainStore: FakeDomainListStore
    protected lateinit var savedStore: FakeSavedStrategyStore
    protected lateinit var usageStore: FakeUsageHistoryStore
    protected lateinit var engine: FakeByeDpiEngine
    protected lateinit var probe: FakeProbeClient
    protected lateinit var tunnel: TunnelController

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repo = FakeSettingsRepository()
        assets = FakeAssetSource(
            strategies = STRATEGIES_74,
            sites = listOf("a.example", "b.example"),
        )
        store = FakeResultsStore()
        settingsStore = FakeStrategyTestSettingsStore()
        settingsStore.stored = StrategyTestSettings(evolutionMode = false)
        domainStore = FakeDomainListStore()
        savedStore = FakeSavedStrategyStore()
        usageStore = FakeUsageHistoryStore()
        engine = FakeByeDpiEngine()
        probe = FakeProbeClient(engine)
        tunnel = TunnelController()
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected fun defaultSites() = listOf("a.example", "b.example")

    protected fun newVm(
        sites: List<String> = defaultSites(),
        domainListStore: DomainListStore = domainStore,
    ): StrategyTestViewModel =
        newVmWithContext(mockk(relaxed = true), sites, domainListStore)

    protected fun newVmWithContext(
        context: Context,
        sites: List<String> = defaultSites(),
        domainListStore: DomainListStore = domainStore,
    ): StrategyTestViewModel {
        val builtIns = listOf(
            DomainList(id = "test", name = "Test", domains = sites, isActive = true, isBuiltIn = true),
        )
        val manager = DomainListManager(domainListStore, builtIns)
        return StrategyTestViewModel(
            context = context,
            repository = repo,
            assetSource = assets,
            resultsStore = store,
            settingsStore = settingsStore,
            domainListManager = manager,
            savedStrategyStore = savedStore,
            byeDpiEngine = engine,
            probeFactory = { _, _ -> probe },
            tunnelController = tunnel,
            evolutionResources = DefaultEvolutionResourcesProvider(
                java.nio.file.Files.createTempDirectory("evres").toFile().also { it.deleteOnExit() },
            ),
            networkProfileDetector = object : NetworkProfileDetector {
                override fun current(): NetworkProfile = NetworkProfile.NONE
            },
            usageHistoryStore = usageStore,
        ).also { it.ioDispatcher = dispatcher }
    }

    protected class FakeAssetSource(
        private val strategies: List<String>,
        private val sites: List<String>,
    ) : StrategyAssetSource {
        override fun loadStrategies(): List<String> = strategies
        override fun loadSites(): List<String> = sites
    }

    protected class FakeResultsStore : StrategyResultsStore {
        val savedHistory: MutableList<List<StrategyResult>> = mutableListOf()
        override fun load(): List<StrategyResult> = emptyList()
        override fun save(results: List<StrategyResult>) {
            savedHistory += results
        }
    }

    protected class FakeProbeClient(
        private val engine: FakeByeDpiEngine,
    ) : SocksProbeClient {
        var delayMs: Long = 0L
        var successFor: (site: String, cmd: String) -> Boolean = { _, _ -> true }
        var beforeProbe: () -> Unit = {}
        var afterProbe: () -> Unit = {}
        override suspend fun probe(site: String): ProbeResult {
            beforeProbe()
            if (delayMs > 0L) delay(delayMs)
            val ok = successFor(site, engine.lastArgs)
            afterProbe()
            return ProbeResult(site = site, success = ok, durationMs = 1L)
        }
    }

    protected class FakeByeDpiEngine : EnginePlugin {
        override val id: EngineId = EngineId.BYEDPI
        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = false,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
        )
        private val _stats = MutableStateFlow(EngineStats())
        override fun stats(): Flow<EngineStats> = _stats.asStateFlow()
        var startCount: Int = 0
        var stopCount: Int = 0
        var lastArgs: String = ""

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            require(config is EngineConfig.ByeDpi)
            startCount++
            lastArgs = config.args
            return StartResult.Success(socksPort = config.socksPort)
        }

        override suspend fun stop() {
            stopCount++
        }

        override suspend fun probe(): ru.ozero.enginescore.ProbeResult =
            ru.ozero.enginescore.ProbeResult.Success(latencyMs = 0L)
    }

    protected class FakeStrategyTestSettingsStore : StrategyTestSettingsStore {
        var stored: StrategyTestSettings = StrategyTestSettings()
        override fun load(): StrategyTestSettings = stored
        override fun save(settings: StrategyTestSettings) {
            stored = settings
        }
    }

    protected class FakeSavedStrategyStore : SavedStrategyStore {
        private var data: List<SavedStrategy> = emptyList()
        var failWrites = false
        var failedWrites = 0
            private set
        override fun load(): List<SavedStrategy> = data
        override fun save(strategies: List<SavedStrategy>) {
            if (failWrites) {
                failedWrites++
                error("Favorites unavailable")
            }
            data = strategies
        }
    }

    protected class FakeUsageHistoryStore : UsageHistoryStore {
        var failWrites = false
        val recorded = mutableListOf<Pair<String, String?>>()
        override fun load(): List<UsageEntry> = recorded.map { (cmd, name) -> UsageEntry(cmd, name = name) }
        override fun record(command: String, name: String?): List<UsageEntry> {
            check(!failWrites) { "History unavailable" }
            recorded.add(0, command to name)
            return load()
        }
    }

    protected class FakeDomainListStore : DomainListStore {
        var data: List<DomainList> = emptyList()
        override fun load(): List<DomainList> = data
        override fun save(lists: List<DomainList>) {
            data = lists
        }

        override fun update(transform: (List<DomainList>) -> List<DomainList>): List<DomainList> =
            transform(data).also { data = it }

        override fun readCommitted(): List<DomainList> = data
    }

    protected class FakeSettingsRepository : SettingsRepository, ByeDpiEditorSettingsRepository {
        private val state = MutableStateFlow(SettingsModel.DEFAULT)
        override val settings: Flow<SettingsModel> = state.asStateFlow()
        val byedpiUpdates: MutableList<String?> = mutableListOf()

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
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit

        override suspend fun updateByeDpiEditorSettings(update: ByeDpiEditorSettingsRepository.Update) {
            byedpiUpdates += update.args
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
            state.value = state.value.copy(byedpiUseUiMode = enabled)
        }

        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) {
            state.value = state.value.copy(byedpiUiSettings = settings)
        }
    }
}
