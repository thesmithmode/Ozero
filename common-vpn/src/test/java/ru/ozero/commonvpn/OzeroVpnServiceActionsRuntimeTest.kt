package ru.ozero.commonvpn

import android.content.Intent
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import ru.ozero.enginescore.EngineId

@RunWith(RobolectricTestRunner::class)
class OzeroVpnServiceActionsRuntimeTest : OzeroVpnServiceRuntimeFixture() {

    @Test
    fun `onStartCommand returns NOT_STICKY when action dispatcher refuses foreground`() {
        val service = preparedService()
        val actionDispatcher = OzeroVpnServiceActionDispatcher(
            latestStartIdSetter = {},
            isChainOrchestratorReady = { false },
            enterForeground = { false },
            isTunnelIdle = { false },
            isStartPending = { false },
            isTerminalStopPending = { false },
            requirePlatformTunnel = { error("Unexpected Android always-on request") },
            clearPlatformRequest = { error("Unexpected explicit STOP") },
            clearStopping = {},
            stopSelf = {},
            startVpn = {},
            stopVpn = {},
            restartVpn = {},
        )
        service.setDependency("actionDispatcher", actionDispatcher)

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = OzeroVpnService.ACTION_START
            },
            0,
            10,
        )

        assertEquals(android.app.Service.START_NOT_STICKY, result)
    }

    @Test
    fun `onStartCommand returns START_STICKY on unknown action`() {
        val service = preparedService()
        var latestStartId = Int.MIN_VALUE
        val actionDispatcher = OzeroVpnServiceActionDispatcher(
            latestStartIdSetter = { latestStartId = it },
            isChainOrchestratorReady = { true },
            enterForeground = { true },
            isTunnelIdle = { false },
            isStartPending = { false },
            isTerminalStopPending = { false },
            requirePlatformTunnel = { error("Unexpected Android always-on request") },
            clearPlatformRequest = { error("Unexpected explicit STOP") },
            clearStopping = {},
            stopSelf = {},
            startVpn = {},
            stopVpn = {},
            restartVpn = {},
        )
        service.setDependency("actionDispatcher", actionDispatcher)

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = "other"
            },
            0,
            11,
        )

        assertEquals(android.app.Service.START_STICKY, result)
        assertEquals(11, latestStartId)
    }

    @Test
    fun `onStartCommand handles null intent as unknown action and records latest id`() {
        val service = preparedService()
        var latestStartId = Int.MIN_VALUE
        val actionDispatcher = OzeroVpnServiceActionDispatcher(
            latestStartIdSetter = { latestStartId = it },
            isChainOrchestratorReady = { true },
            enterForeground = { true },
            isTunnelIdle = { false },
            isStartPending = { false },
            isTerminalStopPending = { false },
            requirePlatformTunnel = { error("Unexpected Android always-on request") },
            clearPlatformRequest = { error("Unexpected explicit STOP") },
            clearStopping = {},
            stopSelf = {},
            startVpn = {},
            stopVpn = {},
            restartVpn = {},
        )
        service.setDependency("actionDispatcher", actionDispatcher)

        val result = service.onStartCommand(null, 0, 101)

        assertEquals(android.app.Service.START_STICKY, result)
        assertEquals(101, latestStartId)
    }

    @Test
    fun `real action dispatcher start action clears stopping and starts coordinator`() {
        val service = preparedServiceForRealDispatcher()
        val startCoordinator = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        service.setLazy("startCoordinator", startCoordinator)
        service.setAtomicBoolean("stopping", true)

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = OzeroVpnService.ACTION_START
            },
            0,
            21,
        )

        assertEquals(android.app.Service.START_STICKY, result)
        assertFalse(service.getAtomicBoolean("stopping"))
        assertEquals(21, service.getAtomicInteger("latestStartId"))
        verify(exactly = 1) { startCoordinator.start(explicit = true) }
    }

    @Test
    fun `Android always-on forwards only idle requests and hands later ids to a terminal stop`() {
        val service = preparedServiceForRealDispatcher()
        val startup = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        val shutdown = mockk<ShutdownCoordinator>(relaxed = true)
        service.setLazy("startCoordinator", startup)
        service.setLazy("shutdownCoord", shutdown)
        val alwaysOn = Intent(android.net.VpnService.SERVICE_INTERFACE)
        fun deliver(id: Int) {
            assertEquals(android.app.Service.START_STICKY, service.onStartCommand(alwaysOn, 0, id))
            assertEquals(id, service.getAtomicInteger("latestStartId"))
        }

        // Hilt's real dispatcher wiring matters: a second platform Intent must not
        // create a second tunnel between start admission and Android establish().
        deliver(301)
        service.setAtomicBoolean("starting", true)
        deliver(302)
        service.setAtomicBoolean("starting", false)
        service.setAtomicBoolean("runtimeConfigRestartInProgress", true)
        service.setAtomicBoolean("stopping", true)
        deliver(303)
        verify(exactly = 1) { startup.start() }
        verify(exactly = 0) { shutdown.stopVpn() }

        service.setAtomicBoolean("runtimeConfigRestartInProgress", false)
        deliver(304)
        verify(exactly = 1) { shutdown.stopVpn() }
        verify(exactly = 1) { startup.start() }
    }

    @Test
    fun `manual START preserves an active teardown reservation but releases a finished one`() {
        val service = preparedServiceForRealDispatcher()
        val startup = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        service.setLazy("startCoordinator", startup)
        val teardown = Job()
        service.setAtomicReference("shutdownJobRef", teardown)
        service.setAtomicBoolean("stopping", true)
        val manual = Intent(OzeroVpnService.ACTION_START)

        service.onStartCommand(manual, 0, 310)
        assertTrue(service.getAtomicBoolean("stopping"))
        assertTrue(service.getAtomicReference("shutdownJobRef") === teardown)
        teardown.complete()
        service.onStartCommand(manual, 0, 311)
        assertFalse(service.getAtomicBoolean("stopping"))
        verify(exactly = 2) { startup.start(explicit = true) }
    }

    @Test
    fun `real action dispatcher refuses start when chain orchestrator is not injected`() {
        val service = Robolectric.buildService(OzeroVpnService::class.java).get()
        val notificationFactory = mockk<OzeroNotificationFactory>(relaxed = true)
        every { notificationFactory.enterForeground(any()) } returns true
        service.setLazy("notificationFactory", notificationFactory)

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = OzeroVpnService.ACTION_START
            },
            0,
            25,
        )

        assertEquals(android.app.Service.START_NOT_STICKY, result)
    }

    @Test
    fun `real action dispatcher stop action delegates to shutdown coordinator`() {
        val service = preparedServiceForRealDispatcher()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setLazy("shutdownCoord", shutdownCoordinator)

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = OzeroVpnService.ACTION_STOP
            },
            0,
            22,
        )

        assertEquals(android.app.Service.START_STICKY, result)
        assertEquals(22, service.getAtomicInteger("latestStartId"))
        verify(exactly = 1) { shutdownCoordinator.stopVpn() }
    }

    @Test
    fun `real action dispatcher idle restart stops self without restart flow`() {
        val service = preparedServiceForRealDispatcher()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setLazy("shutdownCoord", shutdownCoordinator)

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG
            },
            0,
            23,
        )

        assertEquals(android.app.Service.START_STICKY, result)
        assertEquals(23, service.getAtomicInteger("latestStartId"))
        verify(exactly = 0) { shutdownCoordinator.stopVpn(false) }
    }

    @Test
    fun `real action dispatcher active restart enters restart flow`() {
        val service = preparedServiceForRealDispatcher()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val notificationFactory = mockk<OzeroNotificationFactory>(relaxed = true)
        val startCoordinator = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        every { notificationFactory.enterForeground(any()) } returnsMany listOf(true, false)
        service.setLazy("shutdownCoord", shutdownCoordinator)
        service.setLazy("notificationFactory", notificationFactory)
        service.setLazy("startCoordinator", startCoordinator)
        service.setDependency(
            "tunnelController",
            TunnelController().apply {
                onProbing(EngineId.WARP)
                onConnecting(EngineId.WARP)
                onEngineStarted(EngineId.WARP, 2080)
            },
        )

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG
            },
            0,
            24,
        )

        assertEquals(android.app.Service.START_STICKY, result)
        assertEquals(24, service.getAtomicInteger("latestStartId"))
        verify(exactly = 1) { shutdownCoordinator.stopVpn(false) }
    }

    @Test
    fun `restartVpn aborts relaunch when stop is requested during shutdown wait`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val startCoordinator = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        val notificationFactory = mockk<OzeroNotificationFactory>(relaxed = true)
        every { notificationFactory.enterForeground(any()) } returns true
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setDependency("startCoordinator", startCoordinator)
        service.setLazy("notificationFactory", notificationFactory)
        val shutdownJob = Job()
        service.setAtomicReference("shutdownJobRef", shutdownJob)
        service.setAtomicBoolean("stopping", false)

        service.callRestartVpn()
        service.setAtomicBoolean("stopping", true)
        shutdownJob.complete()

        assertTrue(waitUntil { !service.getAtomicBoolean("runtimeConfigRestartInProgress") })
        coVerify(exactly = 0) { startCoordinator.start(any()) }
    }

    @Test
    fun `restartVpn aborts relaunch when restart was cancelled during shutdown wait`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val startCoordinator = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        val notificationFactory = mockk<OzeroNotificationFactory>(relaxed = true)
        every { notificationFactory.enterForeground(any()) } returns true
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setDependency("startCoordinator", startCoordinator)
        service.setLazy("notificationFactory", notificationFactory)
        val shutdownJob = Job()
        service.setAtomicReference("shutdownJobRef", shutdownJob)

        service.callRestartVpn()
        service.setAtomicBoolean("runtimeConfigRestartCancelled", true)
        shutdownJob.complete()

        assertTrue(waitUntil { !service.getAtomicBoolean("runtimeConfigRestartInProgress") })
        assertFalse(service.getAtomicBoolean("runtimeConfigRestartCancelled"))
        coVerify(exactly = 0) { startCoordinator.start(any()) }
    }

    @Test
    fun `onStartCommand routes ACTION_RESTART_RUNTIME_CONFIG when tunnel is busy`() {
        var restartCalled = false
        var latestStartId = Int.MIN_VALUE
        var stopSelfId = Int.MIN_VALUE
        val service = preparedService()
        val actionDispatcher = OzeroVpnServiceActionDispatcher(
            latestStartIdSetter = { latestStartId = it },
            isChainOrchestratorReady = { true },
            enterForeground = { true },
            isTunnelIdle = { false },
            isStartPending = { false },
            isTerminalStopPending = { false },
            requirePlatformTunnel = { error("Unexpected Android always-on request") },
            clearPlatformRequest = { error("Unexpected explicit STOP") },
            clearStopping = {},
            stopSelf = { stopSelfId = it },
            startVpn = {},
            stopVpn = {},
            restartVpn = { restartCalled = true },
        )
        service.setDependency("actionDispatcher", actionDispatcher)

        val result = service.onStartCommand(
            Intent(RuntimeEnvironment.getApplication(), OzeroVpnService::class.java).apply {
                action = OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG
            },
            0,
            12,
        )

        assertEquals(android.app.Service.START_STICKY, result)
        assertEquals(12, latestStartId)
        assertTrue(restartCalled)
    }

    @Test
    fun `stopVpn marks restart as cancelled when restart is running`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val startCoordinator = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setDependency("startCoordinator", startCoordinator)
        service.setAtomicBoolean("runtimeConfigRestartInProgress", true)
        service.setAtomicBoolean("runtimeConfigRestartCancelled", false)

        service.callStopVpn()

        assertTrue(service.getAtomicBoolean("runtimeConfigRestartCancelled"))
        verify(exactly = 1) { shutdownCoordinator.stopVpn() }
    }

    @Test
    fun `stopVpn does not mark cancelled when restart is not in progress`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicBoolean("runtimeConfigRestartInProgress", false)
        service.setAtomicBoolean("runtimeConfigRestartCancelled", false)

        service.callStopVpn()

        assertFalse(service.getAtomicBoolean("runtimeConfigRestartCancelled"))
        verify(exactly = 1) { shutdownCoordinator.stopVpn() }
    }

    @Test
    fun `restartVpn returns immediately if stopping was already true`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setAtomicBoolean("stopping", true)

        service.callRestartVpn()

        assertFalse(service.getAtomicBoolean("runtimeConfigRestartInProgress"))
        verify(exactly = 0) { shutdownCoordinator.stopVpn(false) }
    }

    @Test
    fun `restartVpn aborts relaunch when foreground promotion fails`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val startCoordinator = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        val notificationFactory = mockk<OzeroNotificationFactory>(relaxed = true)
        every { notificationFactory.enterForeground(any()) } returns false
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setDependency("startCoordinator", startCoordinator)
        service.setLazy("notificationFactory", notificationFactory)
        service.setAtomicReference("shutdownJobRef", Job().apply { complete() })
        service.setAtomicInteger("latestStartId", 77)

        service.callRestartVpn()

        verify(exactly = 1) { shutdownCoordinator.stopVpn(false) }
        coVerify(exactly = 0) { startCoordinator.start(any()) }
        assertEquals(77, service.getAtomicInteger("latestStartId"))
        assertFalse(service.getAtomicBoolean("runtimeConfigRestartInProgress"))
        assertFalse(service.getAtomicBoolean("runtimeConfigRestartCancelled"))
    }

    @Test
    fun `restartVpn continues by invoking startCoordinator when foreground promotion succeeds`() {
        val service = preparedService()
        val shutdownCoordinator = mockk<ShutdownCoordinator>(relaxed = true)
        val startCoordinator = mockk<OzeroVpnServiceStartCoordinator>(relaxed = true)
        val notificationFactory = mockk<OzeroNotificationFactory>(relaxed = true)
        every { notificationFactory.enterForeground(any()) } returns true
        service.setDependency("shutdownCoord", shutdownCoordinator)
        service.setDependency("startCoordinator", startCoordinator)
        service.setLazy("notificationFactory", notificationFactory)
        service.setAtomicReference("shutdownJobRef", Job().apply { complete() })

        service.callRestartVpn()

        verify(exactly = 1) { shutdownCoordinator.stopVpn(false) }
        coVerify(timeout = 5_000, exactly = 1) { startCoordinator.start() }
        assertTrue(service.getAtomicBoolean("runtimeConfigRestartInProgress"))
        assertFalse(service.getAtomicBoolean("runtimeConfigRestartCancelled"))
    }
}
