package ru.ozero.commonvpn

import android.net.NetworkCapabilities
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import ru.ozero.enginescore.EngineId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class OzeroVpnServiceOwnershipMatrixTest {
    @Test
    @Config(sdk = [33])
    fun `VPN ownership checks handle another uid and missing platform method`() {
        val caps = mockk<NetworkCapabilities>()
        every { caps.ownerUid } returns 1234
        assertTrue(isOwnVpnNetwork(caps, 1234))
        assertFalse(isOwnVpnNetwork(caps, 5678))
        every { caps.ownerUid } throws NoSuchMethodError()
        assertFalse(isOwnVpnNetwork(caps, 1234))
    }

    @Test
    fun `dispatcher distinguishes ownership pending starts and terminal stops`() {
        val service = Robolectric.buildService(OzeroVpnService::class.java).get()
        val controller = TunnelController()
        service.tunnelController = controller
        val dispatcher = service.lazyValue<OzeroVpnServiceActionDispatcher>("actionDispatcher")
        val idle = dispatcher.callback<Boolean>("isTunnelIdle")
        val startPending = dispatcher.callback<Boolean>("isStartPending")
        val terminalStop = dispatcher.callback<Boolean>("isTerminalStopPending")
        val clearStopping = dispatcher.callback<Unit>("clearStopping")

        assertTrue(idle())
        controller.onProbing(EngineId.WARP)
        controller.onConnecting(EngineId.WARP)
        assertEquals(TunnelState.Connecting(EngineId.WARP), controller.state.value)
        assertTrue(idle())
        service.flag("ownsRuntime").set(true)
        assertFalse(idle())

        for (starting in listOf(false, true)) {
            for (restarting in listOf(false, true)) {
                for (stopping in listOf(false, true)) {
                    service.flag("starting").set(starting)
                    service.flag("runtimeConfigRestartInProgress").set(restarting)
                    service.flag("stopping").set(stopping)
                    assertEquals(starting || restarting, startPending())
                    assertEquals(stopping && !restarting, terminalStop())
                }
            }
        }

        val shutdown = Job()
        service.reference("shutdownJobRef").set(shutdown)
        service.flag("stopping").set(true)
        clearStopping()
        assertTrue(service.flag("stopping").get())
        shutdown.complete()
        clearStopping()
        assertFalse(service.flag("stopping").get())
        service.reference("shutdownJobRef").set(null)
        service.flag("stopping").set(true)
        clearStopping()
        assertFalse(service.flag("stopping").get())
    }

    @Test
    fun `runtime acquisition rejects stopped and destroyed instances and releases its handler`() {
        val service = Robolectric.buildService(OzeroVpnService::class.java).get()
        val router = RuntimeFailureRouter()
        service.runtimeFailureRouter = router
        val coordinator = service.lazyValue<OzeroVpnServiceStartCoordinator>("startCoordinator")
        val deps = coordinator.field<OzeroVpnServiceStartCoordinator.Dependencies>("deps")

        runBlocking {
            service.flag("stopping").set(true)
            assertFalse(deps.acquireRuntime())
            assertFalse(service.flag("ownsRuntime").get())
            service.flag("stopping").set(false)
            service.flag("destroyed").set(true)
            assertFalse(deps.acquireRuntime())
            assertFalse(service.flag("ownsRuntime").get())
            deps.onShutdownCancelled()
            service.flag("destroyed").set(false)
            assertTrue(deps.acquireRuntime())
            assertTrue(service.flag("ownsRuntime").get())
            deps.onShutdownCancelled()
        }
        val handler = service.lazyValue<(EngineId, String) -> Unit>("runtimeFailureHandler")
        router.unbind(handler)
    }

    @Test
    fun `teardown timeout stops only a live waiting service and never transfers ownership`() {
        mockkObject(ServiceTeardownBarrier) {
            coEvery { ServiceTeardownBarrier.awaitIdle(any()) } returns false
            for (interruption in listOf(null, "stopping", "destroyed")) {
                val service = Robolectric.buildService(OzeroVpnService::class.java).get()
                val initialId = shadowOf(service).stopSelfId
                service.field<AtomicInteger>("latestStartId").set(23)
                interruption?.let { service.flag(it).set(true) }
                val coordinator = service.lazyValue<OzeroVpnServiceStartCoordinator>("startCoordinator")
                val deps = coordinator.field<OzeroVpnServiceStartCoordinator.Dependencies>("deps")

                runBlocking { assertFalse(deps.acquireRuntime()) }

                assertFalse(service.flag("ownsRuntime").get())
                assertEquals(if (interruption == null) 23 else initialId, shadowOf(service).stopSelfId)
            }
        }
    }

    @Test
    fun `loss of ownership while preparing restart leaves the active runtime alone`() {
        for (interruption in listOf("ownsRuntime", "destroyed")) {
            val service = Robolectric.buildService(OzeroVpnService::class.java).get()
            service.flag("ownsRuntime").set(true)
            val shutdown = mockk<ShutdownCoordinator>(relaxed = true)
            service.installShutdown {
                service.flag(interruption).set(interruption == "destroyed")
                shutdown
            }

            service.call("restartVpn")

            verify(exactly = 0) { shutdown.stopVpn(any()) }
            assertFalse(service.flag("runtimeConfigRestartInProgress").get())
            assertFalse(service.flag("stopping").get())
        }
    }

    @Test
    fun `destruction while preparing stop prevents a duplicate shutdown`() {
        val service = Robolectric.buildService(OzeroVpnService::class.java).get()
        service.flag("ownsRuntime").set(true)
        val shutdown = mockk<ShutdownCoordinator>(relaxed = true)
        service.installShutdown {
            service.flag("destroyed").set(true)
            shutdown
        }

        service.call("stopVpn")

        verify(exactly = 0) { shutdown.stopVpn(any()) }
    }

    @Test
    fun `cancelled shutdown or destruction during restart prevents foreground relaunch`() = runTest {
        for (destroyed in listOf(false, true)) {
            val service = Robolectric.buildService(OzeroVpnService::class.java).get()
            service.flag("ownsRuntime").set(true)
            service.field<AtomicInteger>("latestStartId").set(31)
            val initialId = shadowOf(service).stopSelfId
            val shutdown = mockk<ShutdownCoordinator>(relaxed = true)
            service.installShutdown { shutdown }
            OzeroVpnService::class.java.getDeclaredField("serviceScope").apply {
                isAccessible = true
                set(service, this@runTest)
            }
            val pending = Job()
            service.reference("shutdownJobRef").set(pending)
            service.call("restartVpn")
            testScheduler.runCurrent()
            verify(exactly = 1) { shutdown.stopVpn(false) }
            assertTrue(service.flag("runtimeConfigRestartInProgress").get())

            service.flag("destroyed").set(destroyed)
            if (destroyed) pending.complete() else pending.cancel()
            testScheduler.runCurrent()

            assertFalse(service.field<Lazy<*>>("notificationFactory\$delegate").isInitialized())
            assertFalse(service.field<Lazy<*>>("startCoordinator\$delegate").isInitialized())
            assertEquals(if (destroyed) initialId else 31, shadowOf(service).stopSelfId)
            if (!destroyed) assertFalse(service.flag("runtimeConfigRestartInProgress").get())
        }
    }

    @Test
    fun `stop and restart respect ownership destruction and an existing stop`() {
        val service = Robolectric.buildService(OzeroVpnService::class.java).get()
        val shutdown = mockk<ShutdownCoordinator>(relaxed = true)
        service.installShutdown { shutdown }
        val pendingStart = Job()
        service.reference("startJobRef").set(pendingStart)
        service.flag("starting").set(true)
        service.call("restartVpn")
        service.call("stopVpn")
        assertTrue(pendingStart.isCancelled)
        assertFalse(service.flag("starting").get())
        assertTrue(service.flag("stopping").get())
        verify(exactly = 0) { shutdown.stopVpn(any()) }

        service.flag("ownsRuntime").set(true)
        service.call("restartVpn")
        verify(exactly = 0) { shutdown.stopVpn(any()) }
        service.flag("runtimeConfigRestartInProgress").set(true)
        service.call("stopVpn")
        assertTrue(service.flag("runtimeConfigRestartCancelled").get())
        verify(exactly = 1) { shutdown.stopVpn() }

        service.flag("destroyed").set(true)
        service.call("stopVpn")
        service.call("restartVpn")
        verify(exactly = 1) { shutdown.stopVpn() }
        assertEquals(
            android.app.Service.START_NOT_STICKY,
            service.onStartCommand(null, 0, 7),
        )
    }

    private fun OzeroVpnService.installShutdown(create: () -> ShutdownCoordinator) {
        OzeroVpnService::class.java.getDeclaredField("shutdownCoord\$delegate").apply {
            isAccessible = true
            set(this@installShutdown, lazy(create))
        }
    }

    private fun Any.fieldValue(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.field(name: String): T = fieldValue(name) as T

    private fun <T> Any.callback(name: String): () -> T = field(name)

    private fun OzeroVpnService.flag(name: String): AtomicBoolean = field(name)

    private fun OzeroVpnService.reference(name: String): AtomicReference<Any?> = field(name)

    private fun <T> OzeroVpnService.lazyValue(name: String): T = field<Lazy<T>>("${name}\$delegate").value

    private fun OzeroVpnService.call(name: String) {
        OzeroVpnService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(this)
    }
}
