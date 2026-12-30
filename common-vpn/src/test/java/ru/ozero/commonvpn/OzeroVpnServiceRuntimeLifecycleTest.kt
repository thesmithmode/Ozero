package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.jupiter.api.assertThrows
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.TrafficMode
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
class OzeroVpnServiceRuntimeLifecycleTest : OzeroVpnServiceRuntimeFixture() {

    @Test
    fun `service can be prepared with injected runtime dependencies`() {
        preparedService()
        assertTrue(true)
    }

    @Test
    fun `injected property accessors accept all runtime collaborators`() {
        val service = Robolectric.buildService(OzeroVpnService::class.java).get()
        val chain = mockk<ChainOrchestrator>(relaxed = true)
        val gateway = mockk<HevTunnelGateway>(relaxed = true)
        val controller = TunnelController()
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        val sessionRecorder = SessionStatsRecorder.NoOp
        val splitRules = SplitTunnelRulesProvider.NoOp
        val health = HealthMonitor()
        val plugins = emptySet<EnginePlugin>()
        val router = RuntimeFailureRouter()

        service.chainOrchestrator = chain
        service.tunnelGateway = gateway
        service.tunnelController = controller
        service.settingsRepository = settingsRepository
        service.sessionStatsRecorder = sessionRecorder
        service.splitTunnelRulesProvider = splitRules
        service.healthMonitor = health
        service.enginePlugins = plugins
        service.runtimeFailureRouter = router
        val killedPids = mutableListOf<Int>()
        service.processKiller = ProcessKiller { killedPids += it }

        assertEquals(chain, service.chainOrchestrator)
        assertEquals(gateway, service.tunnelGateway)
        assertEquals(controller, service.tunnelController)
        assertEquals(settingsRepository, service.settingsRepository)
        assertEquals(sessionRecorder, service.sessionStatsRecorder)
        assertEquals(splitRules, service.splitTunnelRulesProvider)
        assertEquals(health, service.healthMonitor)
        assertEquals(plugins, service.enginePlugins)
        assertEquals(router, service.runtimeFailureRouter)
        service.processKiller.kill(123)
        assertEquals(listOf(123), killedPids)
    }

    @Test
    fun `onCreate rethrows Hilt attach failure in plain Robolectric application`() {
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        val settingsFlow = MutableStateFlow(SettingsModel(trafficMode = TrafficMode.TUN, killswitchEnabled = false))
        every { settingsRepository.settings } returns settingsFlow
        val runtimeFailureRouter = mockk<RuntimeFailureRouter>(relaxed = true)
        val controller = Robolectric.buildService(OzeroVpnService::class.java)
        val service = controller.get()
        service.setDependency("runtimeFailureRouter", runtimeFailureRouter)
        service.setDependency("settingsRepository", settingsRepository)
        service.setDependency("healthMonitor", HealthMonitor())
        service.setDependency("chainOrchestrator", mockk<ChainOrchestrator>(relaxed = true))
        service.setDependency("tunnelGateway", mockk<HevTunnelGateway>())

        assertThrows<IllegalStateException> { service.onCreate() }
        verify(exactly = 0) { runtimeFailureRouter.bind(any()) }
    }

    @Test
    fun `engineExtras returns blank before chain orchestrator injection and joined names after`() {
        val rawService = Robolectric.buildService(OzeroVpnService::class.java).get()
        assertEquals("", rawService.callEngineExtras())

        val service = preparedService()
        val chainOrchestrator = mockk<ChainOrchestrator>(relaxed = true)
        val first = mockk<EnginePlugin> { every { id } returns EngineId.BYEDPI }
        val second = mockk<EnginePlugin> { every { id } returns EngineId.WARP }
        every { chainOrchestrator.activeEngines() } returns listOf(first, second)
        service.setDependency("chainOrchestrator", chainOrchestrator)

        assertEquals("ByeDPI + WARP", service.callEngineExtras())
    }

    @Test
    fun `runtime failure handler delegates to watchdog and returns unit`() {
        val service = preparedService()
        val watchdog = mockk<EngineWatchdogCoordinator>(relaxed = true)
        service.setLazy("engineWatchdog", watchdog)

        service.callRuntimeFailureHandler(EngineId.WARP, "runtime died")

        verify(exactly = 1) { watchdog.handleEngineFailure(EngineId.WARP, "runtime died") }
    }

    @Test
    fun `lazy runtime collaborators are constructed from injected dependencies`() {
        val service = preparedService()
        service.setDependency("tunnelController", TunnelController())
        service.setDependency("sessionStatsRecorder", SessionStatsRecorder.NoOp)
        service.setDependency("splitTunnelRulesProvider", SplitTunnelRulesProvider.NoOp)
        service.setDependency("enginePlugins", emptySet<EnginePlugin>())

        assertTrue(service.forceLazy("notificationFactory") is OzeroNotificationFactory)
        assertTrue(service.forceLazy("tunBuilderHelper") is TunBuilderHelper)
        assertTrue(service.forceLazy("statsLogger") is TunnelStatsLogger)
        assertTrue(service.forceLazy("engineWatchdog") is EngineWatchdogCoordinator)
        assertTrue(service.forceLazy("shutdownCoord") is ShutdownCoordinator)
        assertTrue(service.forceLazy("actionDispatcher") is OzeroVpnServiceActionDispatcher)
        assertTrue(service.forceLazy("startSequence") is StartSequenceCoordinator)
        assertTrue(service.forceLazy("startCoordinator") is OzeroVpnServiceStartCoordinator)
    }

    @Test
    fun `startVpn coordinator lambdas close stale tun and run start sequence`() {
        val service = preparedService()
        val staleTun = mockk<ParcelFileDescriptor>(relaxed = true)
        val startSequence = mockk<StartSequenceCoordinator>(relaxed = true)
        service.setDependency("tunnelController", TunnelController())
        service.setDependency("sessionStatsRecorder", SessionStatsRecorder.NoOp)
        service.setDependency("splitTunnelRulesProvider", SplitTunnelRulesProvider.NoOp)
        service.setDependency("enginePlugins", emptySet<EnginePlugin>())
        service.setLazy("startSequence", startSequence)
        service.setAtomicReference("tunFdRef", staleTun)

        service.callStartVpn()

        assertTrue(waitUntil { !service.getAtomicBoolean("starting") })
        verify(exactly = 1) { staleTun.close() }
        coVerify(exactly = 1) { startSequence.run() }
        assertFalse(service.getAtomicBoolean("runtimeConfigRestartInProgress"))
    }

    @Test
    fun `startVpn coordinator ignores stale tun close failure and still runs start sequence`() {
        val service = preparedService()
        val staleTun = mockk<ParcelFileDescriptor>(relaxed = true)
        val startSequence = mockk<StartSequenceCoordinator>(relaxed = true)
        every { staleTun.close() } throws IllegalStateException("close failed")
        service.setDependency("tunnelController", TunnelController())
        service.setDependency("sessionStatsRecorder", SessionStatsRecorder.NoOp)
        service.setDependency("splitTunnelRulesProvider", SplitTunnelRulesProvider.NoOp)
        service.setDependency("enginePlugins", emptySet<EnginePlugin>())
        service.setLazy("startSequence", startSequence)
        service.setAtomicReference("tunFdRef", staleTun)

        service.callStartVpn()

        assertTrue(waitUntil { !service.getAtomicBoolean("starting") })
        coVerify(exactly = 1) { startSequence.run() }
        assertEquals(null, service.getAtomicReference("tunFdRef"))
    }

    @Test
    fun `startCoordinator close stale tun handles null fd`() {
        val service = preparedService()
        service.setAtomicReference("tunFdRef", null)

        service.getStartCoordinatorDeps().closeStaleTun()

        assertEquals(null, service.getAtomicReference("tunFdRef"))
    }

    @Test
    fun `startCoordinator loadTunnelLibrary can run off main thread`() {
        val service = preparedService()
        var thrown: Throwable? = null
        val thread = Thread {
            try {
                service.getStartCoordinatorDeps().loadTunnelLibrary()
            } catch (t: Throwable) {
                thrown = t
            }
        }

        thread.start()
        thread.join()

        assertEquals(null, thrown)
    }

    @Test
    fun `onDestroy unbinds runtime failure handler and releases socket protector binding`() {
        val runtimeFailureRouter = mockk<RuntimeFailureRouter>(relaxed = true)
        val socketProtector = VpnSocketProtector { true }
        VpnSocketProtectorHolder.bind(socketProtector) { true }

        val service = preparedService()
            .also { it.setDependency("runtimeFailureRouter", runtimeFailureRouter) }
            .also { it.setDependency("socketProtector", socketProtector) }
            .also { it.setDependency("shutdownCoord", mockk<ShutdownCoordinator>(relaxed = true)) }

        try {
            assertTrue(VpnSocketProtectorHolder.protect(1))
            Socket().use { assertTrue(VpnSocketProtectorHolder.protectSocket(it)) }
            service.destroyAndAwait()

            coVerify(exactly = 1) { runtimeFailureRouter.unbind(any()) }
            assertFalse(VpnSocketProtectorHolder.isBound())
            assertFalse(VpnSocketProtectorHolder.protect(1))
            Socket().use { assertFalse(VpnSocketProtectorHolder.protectSocket(it)) }
        } finally {
            VpnSocketProtectorHolder.unbind(socketProtector)
        }
    }

    @Test
    fun `observeKillswitchSetting updates killswitch cache from settings flow`() {
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        val settingsFlow = MutableStateFlow(
            SettingsModel(
                trafficMode = TrafficMode.TUN,
                killswitchEnabled = false,
            ),
        )
        every { settingsRepository.settings } returns settingsFlow
        val service = preparedService(settingsRepository)
        service.callObserveKillswitchSetting()
        settingsFlow.value = SettingsModel(trafficMode = TrafficMode.TUN, killswitchEnabled = true)

        assertTrue(waitUntil { service.getVolatileBoolean("killswitchCached") })
    }

    @Test
    fun `observeKillswitchSetting keeps killswitch disabled for proxy traffic mode`() {
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        val settingsFlow = MutableStateFlow(
            SettingsModel(
                trafficMode = TrafficMode.TUN,
                killswitchEnabled = true,
            ),
        )
        every { settingsRepository.settings } returns settingsFlow
        val service = preparedService(settingsRepository)
        service.callObserveKillswitchSetting()
        assertTrue(waitUntil { service.getVolatileBoolean("killswitchCached") })

        settingsFlow.value = SettingsModel(trafficMode = TrafficMode.PROXY, killswitchEnabled = true)

        assertTrue(waitUntil { !service.getVolatileBoolean("killswitchCached") })
    }
}
