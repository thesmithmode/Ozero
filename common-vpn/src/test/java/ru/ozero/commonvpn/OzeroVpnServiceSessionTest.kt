package ru.ozero.commonvpn

import android.app.Application
import android.app.Service
import android.content.Intent
import dagger.hilt.android.components.ServiceComponent
import dagger.hilt.android.internal.builders.ServiceComponentBuilder
import dagger.hilt.android.internal.managers.ServiceComponentManager
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = OzeroVpnServiceSessionTest.SessionApplication::class)
class OzeroVpnServiceSessionTest {
    class SessionApplication : Application(), GeneratedComponentManager<Any> {
        lateinit var inject: (OzeroVpnService) -> Unit

        override fun generatedComponent(): Any =
            object : GeneratedComponent, ServiceComponentManager.ServiceComponentBuilderEntryPoint {
                override fun serviceComponentBuilder() = object : ServiceComponentBuilder {
                    override fun service(service: Service): ServiceComponentBuilder = this

                    override fun build(): ServiceComponent =
                        object : ServiceComponent, OzeroVpnService_GeneratedInjector {
                            override fun injectOzeroVpnService(service: OzeroVpnService) = inject(service)
                        }
                }
            }
    }

    private val engine = TestEngine()
    private var controller = TunnelController()
    private val router = RuntimeFailureRouter()
    private val gatewayStops = AtomicInteger()
    private val settings = MutableStateFlow(SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = engine.id))

    private fun withService(
        recorder: SessionStatsRecorder = SessionStatsRecorder.NoOp,
        health: HealthMonitor = HealthMonitor(probe = { _, _, _ -> 1L }),
        test: suspend OzeroVpnService.() -> Unit,
    ) {
        val app = RuntimeEnvironment.getApplication() as SessionApplication
        app.inject = { service ->
            service.enginePlugins = setOf(engine)
            service.chainOrchestrator = ChainOrchestrator(service.enginePlugins)
            service.tunnelController = controller
            service.runtimeFailureRouter = router
            service.settingsRepository = mockk<SettingsRepository> {
                every { settings } returns this@OzeroVpnServiceSessionTest.settings
            }
            service.splitTunnelRulesProvider = SplitTunnelRulesProvider.NoOp
            service.sessionStatsRecorder = recorder
            service.healthMonitor = health
            service.tunnelGateway = object : HevTunnelGateway {
                override fun start(config: HevTunnelConfig): Int = error("proxy must not open a TUN")
                override fun stop() {
                    gatewayStops.incrementAndGet()
                }
            }
        }
        val lifecycle = Robolectric.buildService(OzeroVpnService::class.java).create()
        try {
            assertFalse(VpnSocketProtectorHolder.isBound())
            runBlocking { withTimeout(10_000) { lifecycle.get().test() } }
        } finally {
            lifecycle.destroy()
        }
        runBlocking { assertTrue(ServiceTeardownBarrier.awaitIdle(10_000)) }
        assertFalse(VpnSocketProtectorHolder.isBound())
        runBlocking { withTimeout(5_000) { settings.subscriptionCount.first { it == 0 } } }
    }

    @Test
    fun stopCancelsInFlightStartupAndDuplicateStartDoesNotLaunchAnotherEngine() = withService {
        engine.pause = true
        command(OzeroVpnService.ACTION_START, 1)
        engine.entered.await()
        val starting = job("startJobRef")
        command(OzeroVpnService.ACTION_START, 2)
        assertEquals(starting, job("startJobRef"))
        command(OzeroVpnService.ACTION_STOP, 3)
        job("shutdownJobRef").join()
        starting.join()

        assertTrue(starting.isCancelled)
        assertTrue(engine.cancelled.isCompleted)
        assertEquals(1, engine.starts.get())
        assertEquals(1, gatewayStops.get())
        assertEquals(3, shadowOf(this).stopSelfId)
        assertEquals(TunnelState.Idle, controller.state.value)
    }

    @Test
    fun inactiveFailureIsIgnoredButOwnerDeathReleasesRouteAndAllowsFreshSession() = withService {
        command(OzeroVpnService.ACTION_START, 14)
        job("startJobRef").join()
        assertTrue(VpnSocketProtectorHolder.isBound())
        assertEquals(TunnelState.Connected(engine.id, 2080), controller.state.value)
        val route = checkNotNull(controller.activeSocksRoute())
        val cancelled = AtomicInteger()
        assertTrue(route.register { cancelled.incrementAndGet() })
        router.handleEngineFailure(EngineId.SINGBOX, "stale")
        assertEquals(TunnelState.Connected(engine.id, 2080), controller.state.value)
        assertEquals(0, cancelled.get())

        router.handleEngineFailure(engine.id, "binder-died")
        job("shutdownJobRef").join()
        assertEquals(1, cancelled.get())
        assertFalse(route.register {})
        assertEquals(1, engine.stops.get())
        assertEquals(TunnelState.Idle, controller.state.value)

        command(OzeroVpnService.ACTION_START, 15)
        job("startJobRef").join()
        assertEquals(TunnelState.Connected(engine.id, 2080), controller.state.value)
        assertEquals(2, engine.starts.get())
        assertFalse(route.register {})
    }

    @Test
    fun nullRestartLeavesEngineIdleAndDestructionUnbindsFailureHandler() {
        withService {
            command(null, 27)
            assertEquals(27, shadowOf(this).stopSelfId)
            assertEquals(0, engine.starts.get())
        }
        controller.onProbing(engine.id)
        router.handleEngineFailure(engine.id, "late failure")
        assertEquals(TunnelState.Probing(engine.id), controller.state.value)
        assertEquals(0, gatewayStops.get())
    }

    @Test
    fun destructionCompletesAcceptedHistoryAfterLateStartReceipt() {
        val recorder = HistoryRecorder()
        withService(recorder = recorder) {
            try {
                command(OzeroVpnService.ACTION_START, 1)
                recorder.entered.await()
                val startup = job("startJobRef")
                assertIs<TunnelState.Connected>(controller.state.value)
                assertEquals(-1L, ref("sessionIdRef"))
                val terminalRequest = System.currentTimeMillis()
                onDestroy()
                onDestroy()
                assertTrue(ServiceTeardownBarrier.awaitIdle(5_000))
                val teardownFinishedAt = System.currentTimeMillis()
                startup.join()
                assertTrue(startup.isCancelled)
                assertEquals(TunnelState.Idle, controller.state.value)
                assertFalse(VpnSocketProtectorHolder.isBound())
                assertFalse(recorder.release.isCompleted)
                assertFalse(recorder.ended.isCompleted)
                assertEquals(1, engine.stops.get())
                assertEquals(1, gatewayStops.get())
                assertEquals(1, recorder.startCalls.get())
                recorder.release.complete(Unit)
                val completed = recorder.ended.await()
                assertEquals(1L, completed.id)
                assertEquals(SessionStatsRecorder.Status.DISCONNECTED, completed.status)
                assertTrue(completed.endedAt in terminalRequest..teardownFinishedAt)
                assertEquals(0L, completed.rxBytes)
                assertEquals(0L, completed.txBytes)
                assertEquals(1, recorder.endCalls.get())
                assertEquals(-1L, ref("sessionIdRef"))
            } finally {
                recorder.release.complete(Unit)
            }
        }
    }

    @Test
    fun stopAfterAcceptedConnectionBeforeHistoryRegistrationNeverPublishesLateStart() {
        val observedController = spyk(TunnelController())
        controller = observedController
        val pause = StopAdmissionPause(observedController, engine.id)
        val recorder = HistoryRecorder(hold = false)
        val health = mockk<HealthMonitor>()
        every { health.status } returns MutableStateFlow(HealthMonitor.Status.UNKNOWN)
        every { health.stop() } just Runs
        coEvery { health.start(any()) } just Runs
        withService(recorder, health) {
            try {
                command(OzeroVpnService.ACTION_START, 1)
                assertTrue(pause.accepted.await(5, TimeUnit.SECONDS))
                assertIs<TunnelState.Connected>(controller.state.value)
                val startup = job("startJobRef")
                assertTrue(startup.isActive)
                startup.invokeOnCompletion { pause.startupFinished.countDown() }
                pause.stopAdmitted.set(true)
                command(OzeroVpnService.ACTION_STOP, 2)
                assertTrue(startup.isCompleted)
                assertFalse(startup.isCancelled)
                job("shutdownJobRef").join()
                assertEquals(TunnelState.Idle, controller.state.value)
                assertEquals(1, engine.starts.get())
                assertEquals(1, engine.stops.get())
                assertEquals(1, gatewayStops.get())
                assertEquals(0, recorder.startCalls.get())
                assertEquals(0, recorder.endCalls.get())
                assertEquals(-1L, ref("sessionIdRef"))
                assertEquals(null, ref("statsJobRef"))
                coVerify(exactly = 0) { health.start(any()) }
            } finally {
                pause.releaseAcceptedCaller.countDown()
                pause.startupFinished.countDown()
            }
        }
    }

    private class StopAdmissionPause(controller: TunnelController, engineId: EngineId) {
        val accepted = CountDownLatch(1)
        val releaseAcceptedCaller = CountDownLatch(1)
        val startupFinished = CountDownLatch(1)
        val stopAdmitted = AtomicBoolean(false)

        init {
            every { controller.onEngineStarted(engineId, 2080) } answers {
                val owner = assertNotNull(callOriginal())
                accepted.countDown()
                check(releaseAcceptedCaller.await(5, TimeUnit.SECONDS))
                owner
            }
            every { controller.onKillswitchReleased() } answers {
                callOriginal()
                if (stopAdmitted.compareAndSet(true, false)) {
                    // STOP has published stopping but has not yet cancelled startup.
                    releaseAcceptedCaller.countDown()
                    check(startupFinished.await(5, TimeUnit.SECONDS))
                }
            }
        }
    }

    private data class CompletedHistory(
        val id: Long, val endedAt: Long, val rxBytes: Long, val txBytes: Long,
        val status: SessionStatsRecorder.Status,
    )

    private class HistoryRecorder(hold: Boolean = true) : SessionStatsRecorder by SessionStatsRecorder.NoOp {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>().also { if (!hold) it.complete(Unit) }
        val ended = CompletableDeferred<CompletedHistory>()
        val startCalls = AtomicInteger()
        val endCalls = AtomicInteger()

        override suspend fun startSession(engineId: String, startedAt: Long): Long {
            startCalls.incrementAndGet()
            entered.complete(Unit)
            release.await()
            return 1L
        }

        override suspend fun endSession(
            id: Long, endedAt: Long, rxBytes: Long, txBytes: Long,
            durationMs: Long, status: SessionStatsRecorder.Status,
        ) {
            endCalls.incrementAndGet()
            ended.complete(CompletedHistory(id, endedAt, rxBytes, txBytes, status))
        }
    }

    private fun OzeroVpnService.command(action: String?, id: Int) {
        assertEquals(Service.START_STICKY, onStartCommand(action?.let { Intent(it) }, 0, id))
    }

    private fun OzeroVpnService.job(name: String): Job = ref(name) as Job

    private fun OzeroVpnService.ref(name: String): Any? {
        val field = OzeroVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }
        return (field.get(this) as AtomicReference<*>).get()
    }

    private class TestEngine : EnginePlugin {
        override val id = EngineId.BYEDPI
        override val capabilities = EngineCapabilities(true, true, false, true, false, false)
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        var pause = false

        override fun buildProxyConfig(settings: SettingsModel?) = EngineConfig.ByeDpi(socksPort = 2080)
        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            starts.incrementAndGet()
            entered.complete(Unit)
            if (pause) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            return StartResult.Success(2080)
        }

        override suspend fun stop() {
            stops.incrementAndGet()
        }
        override suspend fun probe() = ProbeResult.Success(1)
        override fun stats() = emptyFlow<EngineStats>()
    }
}
