package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StartSequenceStopBoundaryTest {
    private val settings = mockk<SettingsRepository>()
    private val rules = mockk<SplitTunnelRulesProvider>()
    private val controller = TunnelController()
    private val watchdog = mockk<EngineWatchdogCoordinator>(relaxed = true)
    private val stopping = AtomicBoolean()
    private val updates = mutableListOf<Boolean>()
    private var stopRequests = 0
    private val model = SettingsModel(manualEngine = EngineId.WARP, killswitchEnabled = false)

    private fun coordinator(vararg plugins: EnginePlugin) = StartSequenceCoordinator(
        packageName = "ru.ozero.app",
        deps = StartSequenceCollaborators(
            enginePlugins = plugins.toSet(),
            chainOrchestrator = mockk(),
            tunnelController = controller,
            tunnelGateway = mockk(),
            healthMonitor = mockk(),
            tunBuilderHelper = mockk(),
            engineWatchdog = watchdog,
            statsLogger = mockk(),
            splitTunnelRulesProvider = rules,
            settingsRepository = settings,
            sessionStatsRecorder = mockk(),
        ),
        state = StartSequenceState(
            AtomicReference(null), AtomicReference(null), AtomicReference(null),
            AtomicReference(0L), AtomicReference(0L), stopping,
        ),
        killswitchSetter = { updates.add(it) },
        stopVpnRequest = { stopRequests++ },
    )

    private fun assertNoStartup() {
        assertTrue(updates.isEmpty())
        assertEquals(TunnelState.Idle, controller.state.value)
        assertEquals(0, stopRequests)
        verify(exactly = 0) { watchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun stopWhileWaitingForSettingsDoesNotReopenStartupOrReadRules() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        every { settings.settings } returns flow {
            entered.complete(Unit)
            release.await()
            emit(model.copy(splitMode = SplitTunnelMode.ALLOWLIST))
        }
        val startup = launch { coordinator().run() }
        entered.await()
        stopping.set(true)
        release.complete(Unit)
        startup.join()
        assertNoStartup()
        coVerify(exactly = 0) { rules.allowlistPackages() }
    }

    @Test
    fun stopWhileWaitingForSplitRulesDoesNotPublishFailure() = runTest {
        every { settings.settings } returns flowOf(model.copy(splitMode = SplitTunnelMode.BLOCKLIST))
        coEvery { rules.blocklistPackages() } coAnswers {
            stopping.set(true)
            emptySet()
        }
        coordinator().run()
        assertNoStartup()
    }

    @Test
    fun cancelledSettingsReadDoesNotLaunchWithDefaults() = runTest {
        every { settings.settings } returns flow { throw CancellationException("settings cancelled") }
        val error = assertFailsWith<CancellationException> { coordinator().run() }
        assertEquals("settings cancelled", error.message)
        assertNoStartup()
    }

    @Test
    fun cancelledRulesAreNotTreatedAsAnEmptyList() = runTest {
        for (mode in listOf(SplitTunnelMode.BLOCKLIST, SplitTunnelMode.ALLOWLIST)) {
            every { settings.settings } returns flowOf(model.copy(splitMode = mode))
            coEvery { rules.blocklistPackages() } throws CancellationException("rules cancelled")
            coEvery { rules.allowlistPackages() } throws CancellationException("rules cancelled")
            val error = assertFailsWith<CancellationException> { coordinator().run() }
            assertEquals("rules cancelled", error.message)
            assertNoStartup()
        }
    }

    @Test
    fun stoppedCandidateLookupDoesNotLoadNextEngineOrReportUnreachable() = runTest {
        val first = mockk<EnginePlugin>()
        val next = mockk<EnginePlugin>()
        every { first.id } returns EngineId.WARP
        every { next.id } returns EngineId.FPTN
        every { first.capabilities } returns mockk { every { providesLocalSocksWithoutUpstream } returns true }
        val auto = model.copy(manualEngine = null, engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN))
        every { settings.settings } returns flowOf(auto)
        coEvery { first.buildManualConfigAwaitingStorage(any()) } coAnswers {
            stopping.set(true)
            null
        }
        coEvery { next.buildManualConfigAwaitingStorage(any()) } returns null
        coordinator(first, next).run()
        coVerify(exactly = 0) { next.buildManualConfigAwaitingStorage(any()) }
        assertEquals(TunnelState.Idle, controller.state.value)
        assertEquals(0, stopRequests)
        verify(exactly = 0) { watchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun cancelledPreflightDoesNotTriggerAnotherCandidateOrFailureNotification() = runTest {
        val engine = mockk<EnginePlugin>()
        every { engine.id } returns EngineId.WARP
        every { engine.capabilities } returns mockk { every { providesLocalSocksWithoutUpstream } returns true }
        coEvery { engine.buildProxyConfigAwaitingStorage(any()) } returns EngineConfig.WarpProxy(1080)
        every { engine.preflight() } returns EnginePreflight { throw CancellationException("cancelled preflight") }
        every { settings.settings } returns flowOf(
            model.copy(
                manualEngine = null,
                trafficMode = TrafficMode.PROXY,
                engineAutoPriority = listOf(EngineId.WARP),
            ),
        )
        val error = assertFailsWith<CancellationException> { coordinator(engine).run() }
        assertEquals("cancelled preflight", error.message)
        assertEquals(0, stopRequests)
        verify(exactly = 0) { watchdog.handleEngineFailure(any(), any()) }
    }
}
