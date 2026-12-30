package ru.ozero.app.ui.strategy

import android.content.Context
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StrategyScanRecoveryPathsTest {
    private val dispatcher = StandardTestDispatcher()
    private val engine = mockk<EnginePlugin>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private val domains = mockk<DomainListManager>(relaxed = true)
    private val results = mockk<StrategyResultsStore>(relaxed = true)
    private lateinit var vm: StrategyTestViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { domains.getActiveDomains(any()) } returns listOf("a.example", "b.example")
        every { context.startForegroundService(any()) } throws SecurityException("denied")
        vm = StrategyTestViewModel(
            context,
            mockk(),
            mockk<StrategyAssetSource> {
                every { loadStrategies() } returns listOf("first", "second")
            },
            results,
            mockk<StrategyTestSettingsStore> {
                every { load() } returns StrategyTestSettings(evolutionMode = false, timeoutSeconds = 1)
            },
            domains,
            mockk(relaxed = true),
            engine,
            { _, _ -> error("unexpected probe") },
            TunnelController(),
            mockk(),
            mockk(),
            mockk(relaxed = true),
        ).apply { ioDispatcher = dispatcher }
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun stoppingBeforeStartReleasesTheServiceAndAllowsTheNextScan() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onStop()
        advanceUntilIdle()
        assertFalse(vm.isRunning.value)
        verify(exactly = 1) { context.stopService(any()) }
        verify(exactly = 0) { results.save(any()) }

        coEvery { engine.start(any(), any()) } returns StartResult.Failure("busy")
        vm.onStart()
        advanceUntilIdle()

        assertEquals(2, vm.strategies.value.size)
        assertTrue(vm.strategies.value.all { it.isCompleted })
        verify(exactly = 1) { results.save(vm.strategies.value) }
    }

    @Test
    fun timeoutAndRejectionCompleteEachCommandEvenWhenStopFails() = runTest(dispatcher) {
        advanceUntilIdle()
        var calls = 0
        coEvery { engine.start(any(), any()) } coAnswers {
            if (++calls == 1) awaitCancellation()
            StartResult.Failure("busy")
        }
        coEvery { engine.stop() } throws IllegalStateException()
        vm.onStart()
        vm.onStart()
        advanceUntilIdle()
        val rows = vm.strategies.value.associateBy { it.command }
        assertEquals(2, calls)
        assertEquals("start timeout", rows.getValue("first").lastError)
        assertTrue(rows.getValue("second").lastError!!.contains("busy"))
        assertTrue(rows.values.all { it.isCompleted && it.currentProgress == 2 && it.successCount == 0 })
        assertFalse(vm.isRunning.value)
        verify(exactly = 1) { results.save(vm.strategies.value) }
    }

    @Test
    fun dismissedSiteErrorCanRetryAndRecoverAfterUnexpectedException() = runTest(dispatcher) {
        advanceUntilIdle()
        every { domains.getActiveDomains(any()) } returns emptyList()
        vm.onStart()
        advanceUntilIdle()
        assertEquals(StrategyTestError.NoSites, vm.errorMessage.value)
        vm.onErrorDismiss()
        assertEquals(null, vm.errorMessage.value)
        every { domains.getActiveDomains(any()) } returns listOf("a.example")
        for (message in listOf(null, "private exception details")) {
            coEvery { engine.start(any(), any()) } throws IllegalStateException(message)
            vm.onStart()
            advanceUntilIdle()
            assertEquals(StrategyRunSummary.Failed, vm.runSummary.value)
            assertEquals(null, vm.errorMessage.value)
            assertTrue(vm.strategies.value.isNotEmpty())
            assertTrue(vm.strategies.value.all { it.lastError == null })
            assertFalse(vm.isRunning.value)
        }
        coEvery { engine.start(any(), any()) } returns StartResult.Failure("busy")
        vm.onStart()
        advanceUntilIdle()
        assertEquals(null, vm.runSummary.value)
        verify(exactly = 4) { context.stopService(any()) }
    }

    @Test
    fun failedInitialReadsUseDefaultsAndStillAllowUserToStart() = runTest(dispatcher) {
        vm.viewModelScope.cancel()
        val assets = mockk<StrategyAssetSource>()
        val settings = mockk<StrategyTestSettingsStore>()
        val saved = mockk<SavedStrategyStore>()
        val usage = mockk<UsageHistoryStore>()
        every { results.load() } throws IllegalStateException("results")
        every { assets.loadStrategies() } throws IllegalStateException("assets")
        every { domains.load() } throws IllegalStateException("domains")
        every { settings.load() } throws IllegalStateException("settings")
        every { saved.load() } throws IllegalStateException("saved")
        every { usage.load() } throws IllegalStateException("history")
        every { domains.getActiveDomains(any()) } returns emptyList()
        vm = StrategyTestViewModel(
            context, mockk(), assets, results, settings, domains, saved, engine,
            { _, _ -> error("unexpected probe") }, TunnelController(), mockk(), mockk(), usage,
        ).apply { ioDispatcher = dispatcher }
        advanceUntilIdle()
        assertTrue(vm.strategies.value.isEmpty())
        assertTrue(vm.domainLists.value.isEmpty())
        assertTrue(vm.savedStrategies.value.isEmpty())
        assertTrue(vm.usageHistory.value.isEmpty())
        assertEquals(StrategyTestSettings(), vm.settings.value)
        verify {
            results.load()
            assets.loadStrategies()
            domains.load()
            settings.load()
            saved.load()
            usage.load()
        }
        vm.onStart()
        advanceUntilIdle()
        assertEquals(StrategyTestError.NoSites, vm.errorMessage.value)
    }
}
