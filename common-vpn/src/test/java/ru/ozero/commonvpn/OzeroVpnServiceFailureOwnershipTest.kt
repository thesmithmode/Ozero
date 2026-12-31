package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import ru.ozero.enginescore.EngineId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class OzeroVpnServiceFailureOwnershipTest : OzeroVpnServiceRuntimeFixture() {
    @Test
    fun lateRuntimeFailureCannotCancelTheReplacementButItsOwnFailureCan() = runTest {
        val gate = StopAdmissionGate()
        val fixture = boundRuntime(this, gate::startId)
        val service = fixture.service
        val controller = fixture.controller
        val router = fixture.router
        val stopIds = fixture.stopIds
        val pendingStart = Job()
        service.setAtomicReference("startJobRef", pendingStart)
        service.setAtomicBoolean("starting", true)
        service.setAtomicBoolean("runtimeConfigRestartInProgress", true)
        controller.connect(EngineId.BYEDPI)
        val error = AtomicReference<Throwable?>()
        val late = thread(isDaemon = true) {
            runCatching { router.handleEngineFailure(EngineId.BYEDPI, "old fixture runtime failure") }
                .onFailure { error.set(it) }
        }
        try {
            try {
                assertTrue(gate.entered.await(3, TimeUnit.SECONDS))
                assertTrue(controller.state.value is TunnelState.Failed)
                controller.reset()
                controller.connect(EngineId.FPTN)
            } finally {
                gate.proceed.countDown()
                late.join(3000)
            }
            assertFalse(late.isAlive)
            assertNull(error.get())
            assertEquals(TunnelState.Connected(EngineId.FPTN, 1080), controller.state.value)
            assertFalse(service.flag("runtimeConfigRestartCancelled").get())
            assertFalse(service.flag("stopping").get())
            assertTrue(pendingStart.isActive)
            assertTrue(service.flag("starting").get())
            assertTrue(stopIds.isEmpty())
            coVerify(exactly = 0) { service.chainOrchestrator.stop() }

            router.handleEngineFailure(EngineId.FPTN, "current fixture runtime failure")
            assertTrue(service.flag("runtimeConfigRestartCancelled").get())
            assertTrue(service.flag("stopping").get())
            assertTrue(pendingStart.isCancelled)
            advanceUntilIdle()
            assertEquals(TunnelState.Idle, controller.state.value)
            assertFalse(service.flag("starting").get())
            assertEquals(listOf(42), stopIds)
            coVerify(exactly = 1) { service.chainOrchestrator.stop() }
        } finally {
            pendingStart.cancel()
            @Suppress("UNCHECKED_CAST")
            val handler = service.forceLazy("runtimeFailureHandler") as (EngineId, String) -> Unit
            router.unbind(handler)
            service.field<CoroutineScope>("serviceScope").cancel()
        }
    }

    @Test
    fun runtimeFailureDuringDestructionDoesNotRequestAnotherShutdown() = runTest {
        val admissions = AtomicInteger()
        val fixture = boundRuntime(this) { admissions.incrementAndGet() }
        val service = fixture.service
        val controller = fixture.controller
        val router = fixture.router
        val shutdown = fixture.shutdown
        val stopIds = fixture.stopIds
        val inFlight = Job()
        service.setAtomicReference("shutdownJobRef", inFlight)
        controller.connect(EngineId.BYEDPI)
        service.setAtomicBoolean("runtimeConfigRestartInProgress", true)
        try {
            // Destruction marks the instance immediately, but its cleanup waits for the coordinator
            // and continues asynchronously; the failure router is still bound in that interval.
            synchronized(shutdown) {
                service.onDestroy()
                assertTrue(service.flag("destroyed").get())
                assertFalse(service.flag("stopping").get())
                router.handleEngineFailure(EngineId.BYEDPI, "failure during fixture destruction")
                assertTrue(controller.state.value is TunnelState.Failed)
                assertFalse(service.flag("runtimeConfigRestartCancelled").get())
            }
            assertEquals(0, admissions.get())
            assertTrue(stopIds.isEmpty())
            coVerify(exactly = 0) { service.chainOrchestrator.stop() }
        } finally {
            inFlight.complete()
            runBlocking { assertTrue(ServiceTeardownBarrier.awaitIdle(10_000)) }
        }
    }

    @Test
    fun destructionWhileFailureWaitsForShutdownAdmissionDoesNotRequestAnotherShutdown() = runTest {
        val admissions = AtomicInteger()
        val fixture = boundRuntime(this) { admissions.incrementAndGet() }
        val service = fixture.service
        val controller = fixture.controller
        val router = fixture.router
        val shutdown = fixture.shutdown
        val stopIds = fixture.stopIds
        val inFlight = Job()
        service.setAtomicReference("shutdownJobRef", inFlight)
        controller.connect(EngineId.BYEDPI)
        service.setAtomicBoolean("runtimeConfigRestartInProgress", true)
        val error = AtomicReference<Throwable?>()
        var late: Thread? = null
        try {
            synchronized(shutdown) {
                late = thread(isDaemon = true) {
                    runCatching { router.handleEngineFailure(EngineId.BYEDPI, "failure before fixture destruction") }
                        .onFailure { error.set(it) }
                }
                val worker = checkNotNull(late)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (!worker.isWaitingForAdmission() && worker.isAlive && System.nanoTime() < deadline) {
                    Thread.sleep(1)
                }
                assertTrue(worker.isWaitingForAdmission())
                assertTrue(controller.state.value is TunnelState.Failed)
                service.onDestroy()
                assertTrue(service.flag("destroyed").get())
            }
            val worker = checkNotNull(late)
            worker.join(3000)
            assertFalse(worker.isAlive)
            assertNull(error.get())
            assertEquals(0, admissions.get())
            assertFalse(service.flag("runtimeConfigRestartCancelled").get())
            assertTrue(stopIds.isEmpty())
            coVerify(exactly = 0) { service.chainOrchestrator.stop() }
        } finally {
            // Also release the fixture if an assertion failed before onDestroy.
            if (!service.flag("destroyed").get()) service.onDestroy()
            late?.join(3000)
            inFlight.complete()
            runBlocking { assertTrue(ServiceTeardownBarrier.awaitIdle(10_000)) }
        }
    }

    private fun Thread.isWaitingForAdmission(): Boolean =
        state == Thread.State.BLOCKED &&
            stackTrace.any {
                it.className == OzeroVpnService::class.java.name && it.methodName == "stopVpnForFailure"
            }

    private data class BoundRuntime(
        val service: OzeroVpnService,
        val controller: TunnelController,
        val router: RuntimeFailureRouter,
        val shutdown: ShutdownCoordinator,
        val stopIds: MutableList<Int>,
    )

    private suspend fun boundRuntime(scope: CoroutineScope, latestStartId: () -> Int): BoundRuntime {
        val service = preparedService()
        val controller = TunnelController()
        val router = RuntimeFailureRouter()
        service.tunnelController = controller
        service.runtimeFailureRouter = router
        service.enginePlugins = emptySet()
        service.sessionStatsRecorder = SessionStatsRecorder.NoOp
        service.setLazy("notificationFactory", mockk<OzeroNotificationFactory>(relaxed = true))
        service.setAtomicBoolean("ownsRuntime", false)
        coEvery { service.chainOrchestrator.stop() } returns Unit
        every { service.tunnelGateway.stop() } returns Unit
        val stopIds = mutableListOf<Int>()
        val shutdown = service.testShutdown(scope, latestStartId, stopIds)
        service.setDependency("shutdownCoord", shutdown)

        // Use the same binding callback that a successful runtime acquisition uses, without starting a service.
        assertTrue(service.getStartCoordinatorDeps().acquireRuntime())
        return BoundRuntime(service, controller, router, shutdown, stopIds)
    }

    private fun OzeroVpnService.testShutdown(
        scope: CoroutineScope,
        latestStartId: () -> Int,
        stopIds: MutableList<Int>,
    ) = ShutdownCoordinator(
        scope = scope,
        deps = ShutdownCollaborators(
            tunnelController, healthMonitor, chainOrchestrator, tunnelGateway,
            mockk<TunnelStatsLogger>(relaxed = true),
            mockk<EngineWatchdogCoordinator>(relaxed = true),
            sessionStatsRecorder,
        ),
        state = ShutdownState(
            field("tunFdRef"), field("tunIfaceNameRef"), field("lockdownStartupFdRef"),
            field("sessionStartMsRef"), field("sessionIdRef"), field("startJobRef"),
            field("shutdownJobRef"), flag("starting"), flag("stopping"), flag("stopSignal"),
        ),
        latestStartIdProvider = latestStartId,
        stopForegroundRequest = {},
        stopSelfRequest = { stopIds += it },
    )

    private fun TunnelController.connect(engineId: EngineId) {
        onProbing(engineId)
        onConnecting(engineId)
        onEngineStarted(engineId, 1080)
    }

    private fun OzeroVpnService.flag(name: String): AtomicBoolean = field(name)

    @Suppress("UNCHECKED_CAST")
    private fun <T> OzeroVpnService.field(name: String): T {
        val field = OzeroVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }
        return field.get(this) as T
    }

    private class StopAdmissionGate {
        private val first = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)

        fun startId(): Int {
            if (first.compareAndSet(true, false)) {
                entered.countDown()
                check(proceed.await(3, TimeUnit.SECONDS))
            }
            return 42
        }
    }
}
