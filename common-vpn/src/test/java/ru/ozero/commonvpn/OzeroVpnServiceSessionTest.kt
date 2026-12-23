package ru.ozero.commonvpn

import android.app.Application
import android.app.Service
import android.content.Intent
import dagger.hilt.android.components.ServiceComponent
import dagger.hilt.android.internal.builders.ServiceComponentBuilder
import dagger.hilt.android.internal.managers.ServiceComponentManager
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager
import io.mockk.every
import io.mockk.mockk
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    private val controller = TunnelController()
    private val router = RuntimeFailureRouter()
    private val gatewayStops = AtomicInteger()
    private val settings = MutableStateFlow(SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = engine.id))

    private fun withService(test: suspend OzeroVpnService.() -> Unit) {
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
            service.sessionStatsRecorder = SessionStatsRecorder.NoOp
            service.healthMonitor = HealthMonitor(probe = { _, _, _ -> 1L })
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

    private fun OzeroVpnService.command(action: String?, id: Int) {
        assertEquals(Service.START_STICKY, onStartCommand(action?.let { Intent(it) }, 0, id))
    }

    private fun OzeroVpnService.job(name: String): Job {
        val field = OzeroVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }
        return (field.get(this) as AtomicReference<*>).get() as Job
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
