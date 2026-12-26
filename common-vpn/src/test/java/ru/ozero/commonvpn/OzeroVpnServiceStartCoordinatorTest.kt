package ru.ozero.commonvpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OzeroVpnServiceStartCoordinatorTest {

    @Test
    fun `denied runtime ownership leaves the tunnel untouched and permits a later start`() = runTest {
        var allowed = false
        val fixture = fixture(acquireRuntime = { allowed })

        fixture.coordinator.start()
        runCurrent()
        assertEquals(0, fixture.closeStaleTunCalls)
        assertEquals(0, fixture.startSequenceCalls)
        assertEquals(false, fixture.starting.get())

        allowed = true
        fixture.coordinator.start()
        runCurrent()
        assertEquals(1, fixture.closeStaleTunCalls)
        assertEquals(1, fixture.startSequenceCalls)
    }

    @Test
    fun `cancelled previous shutdown does not acquire runtime`() = runTest {
        var cancelled = 0
        var acquisitions = 0
        val fixture = fixture(
            acquireRuntime = {
                acquisitions++
                true
            },
            onShutdownCancelled = { cancelled++ },
        )
        val shutdown = Job()
        fixture.shutdownJobRef.set(shutdown)
        fixture.coordinator.start()
        runCurrent()
        shutdown.cancel(CancellationException("shutdown cancelled"))
        runCurrent()

        assertEquals(1, cancelled)
        assertEquals(0, acquisitions)
        assertEquals(0, fixture.startSequenceCalls)
        assertEquals(shutdown, fixture.shutdownJobRef.get())
        assertEquals(false, fixture.starting.get())
    }

    @Test
    fun `start resets runtime flags and runs immediate start sequence`() = runTest {
        val fixture = fixture()
        fixture.stopSignal.set(true)
        fixture.restartCancelled.set(true)
        fixture.restartInProgress.set(true)

        fixture.coordinator.start()
        runCurrent()

        assertEquals(false, fixture.stopSignal.get())
        assertEquals(false, fixture.restartCancelled.get())
        assertEquals(false, fixture.restartInProgress.get())
        assertEquals(false, fixture.starting.get())
        assertEquals(1, fixture.closeStaleTunCalls)
        assertEquals(1, fixture.killswitchReleasedCalls)
        assertEquals(1, fixture.loadCalls)
        assertEquals(1, fixture.startSequenceCalls)
        assertNotNull(fixture.startJobRef.get())
    }

    @Test
    fun `duplicate start is ignored while first start is active`() = runTest {
        val blocker = CompletableDeferred<Unit>()
        val fixture = fixture(startSequence = { blocker.await() })

        fixture.coordinator.start()
        fixture.coordinator.start()
        runCurrent()

        assertEquals(1, fixture.closeStaleTunCalls)
        assertEquals(1, fixture.loadCalls)
        assertEquals(1, fixture.startSequenceCalls)

        blocker.complete(Unit)
        runCurrent()
        assertEquals(false, fixture.starting.get())
    }

    @Test
    fun `accepted explicit start keeps its confirmation when duplicate starts arrive during shutdown`() = runTest {
        val shutdown = Job()
        val fixture = fixture()
        fixture.shutdownJobRef.set(shutdown)

        fixture.coordinator.start(explicit = true)
        runCurrent()
        fixture.coordinator.start(explicit = false) // System always-on request.
        fixture.coordinator.start(explicit = true) // Repeated user request.
        shutdown.complete()
        runCurrent()

        assertEquals(listOf(true), fixture.explicitStarts)
    }

    @Test
    fun `ignored explicit start cannot confirm a pending or later automatic start`() = runTest {
        val shutdown = Job()
        val fixture = fixture()
        fixture.shutdownJobRef.set(shutdown)

        fixture.coordinator.start(explicit = false)
        runCurrent()
        fixture.coordinator.start(explicit = true)
        shutdown.complete()
        runCurrent()
        fixture.coordinator.start(explicit = false)
        runCurrent()

        assertEquals(listOf(false, false), fixture.explicitStarts)
    }

    @Test
    fun `cancelled explicit start cannot confirm a later automatic start`() = runTest {
        val shutdown = Job()
        val fixture = fixture()
        fixture.shutdownJobRef.set(shutdown)
        fixture.coordinator.start(explicit = true)
        runCurrent()
        fixture.startJobRef.getAndSet(null)!!.cancel()
        runCurrent()
        shutdown.complete()
        fixture.coordinator.start(explicit = false)
        runCurrent()

        assertEquals(listOf(false), fixture.explicitStarts)
    }

    @Test
    fun `start waits previous shutdown and clears shutdown reference`() = runTest {
        val shutdown = Job()
        val fixture = fixture()
        fixture.shutdownJobRef.set(shutdown)

        fixture.coordinator.start()
        runCurrent()

        assertEquals(0, fixture.startSequenceCalls)
        assertEquals(shutdown, fixture.shutdownJobRef.get())
        assertEquals(0, fixture.closeStaleTunCalls)
        assertEquals(0, fixture.killswitchReleasedCalls)
        assertEquals(0, fixture.loadCalls)

        shutdown.complete()
        runCurrent()

        assertEquals(1, fixture.startSequenceCalls)
        assertNull(fixture.shutdownJobRef.get())
        assertEquals(false, fixture.starting.get())
    }

    @Test
    fun `a slow shutdown keeps its TUN and then starts the one queued request`() = runTest {
        val shutdown = Job()
        val fixture = fixture()
        fixture.shutdownJobRef.set(shutdown)
        fixture.starting.set(true) // Last generation was interrupted and detached by STOP.
        fixture.stopSignal.set(true)
        fixture.restartCancelled.set(true)

        fixture.coordinator.start()
        runCurrent()
        advanceTimeBy(201L)
        runCurrent()
        fixture.coordinator.start()
        runCurrent()
        assertEquals(shutdown, fixture.shutdownJobRef.get())
        assertEquals(0, fixture.startSequenceCalls)
        assertEquals(0, fixture.closeStaleTunCalls)
        assertEquals(0, fixture.killswitchReleasedCalls)
        assertEquals(true, fixture.stopSignal.get())
        assertEquals(true, fixture.restartCancelled.get())

        shutdown.complete()
        runCurrent()
        assertEquals(1, fixture.closeStaleTunCalls)
        assertEquals(1, fixture.startSequenceCalls)
        assertNull(fixture.shutdownJobRef.get())
    }

    @Test
    fun `cancel before dispatch releases this start without touching the TUN`() = runTest {
        val fixture = fixture()
        fixture.coordinator.start()
        // STOP removes the public reference before cancelling this generation.
        fixture.startJobRef.getAndSet(null)!!.cancel()
        runCurrent()
        assertEquals(false, fixture.starting.get())
        assertEquals(0, fixture.closeStaleTunCalls)
        assertEquals(0, fixture.startSequenceCalls)
        fixture.coordinator.start()
        runCurrent()
        assertEquals(1, fixture.startSequenceCalls)
    }

    @Test
    fun `superseded shutdown cannot authorize a new startup`() = runTest {
        val first = Job()
        val second = Job()
        val fixture = fixture()
        fixture.shutdownJobRef.set(first)
        fixture.coordinator.start()
        runCurrent()
        fixture.shutdownJobRef.set(second)
        first.complete()
        runCurrent()
        assertEquals(second, fixture.shutdownJobRef.get())
        assertEquals(0, fixture.closeStaleTunCalls)
        assertEquals(0, fixture.startSequenceCalls)
        second.complete()
        fixture.coordinator.start()
        runCurrent()
        assertEquals(1, fixture.startSequenceCalls)
    }

    @Test
    fun `finishing an interrupted start does not release its replacement while shutdown owns the tunnel`() = runTest {
        val oldNative = CompletableDeferred<Unit>()
        var first = true
        val fixture = fixture(startSequence = {
            if (first) {
                first = false
                withContext(NonCancellable) { oldNative.await() }
            }
        })
        fixture.coordinator.start()
        runCurrent()
        val detached = checkNotNull(fixture.startJobRef.getAndSet(null))
        detached.cancel()
        val cleanup = Job()
        fixture.shutdownJobRef.set(cleanup)
        fixture.coordinator.start()
        runCurrent()
        val replacement = checkNotNull(fixture.startJobRef.get())
        oldNative.complete(Unit)
        runCurrent()
        assertEquals(true, detached.isCompleted)
        assertEquals(true, fixture.starting.get())
        assertEquals(replacement, fixture.startJobRef.get())
        assertEquals(false, replacement.isCompleted)
        assertEquals(1, fixture.startSequenceCalls)

        cleanup.complete()
        runCurrent()
        assertEquals(2, fixture.startSequenceCalls)
        assertEquals(false, fixture.starting.get())
    }

    @Test
    fun `a reservation cannot be stolen before its teardown job is published or after cleanup finished`() = runTest {
        val fixture = fixture()
        fixture.starting.set(true)
        fixture.coordinator.start()
        assertNull(fixture.startJobRef.get())
        val complete = Job().apply { complete() }
        fixture.shutdownJobRef.set(complete)
        fixture.coordinator.start()
        runCurrent()
        assertNull(fixture.startJobRef.get())
        assertEquals(0, fixture.closeStaleTunCalls)
        assertEquals(0, fixture.startSequenceCalls)
    }

    @Test
    fun `STOP during external VPN release delay prevents entering any engine`() = runTest {
        val fixture = fixture(externalVpnActive = true)
        fixture.coordinator.start()
        runCurrent()
        fixture.stopping.set(true)
        advanceTimeBy(11L)
        runCurrent()
        assertEquals(0, fixture.startSequenceCalls)
        assertEquals(false, fixture.starting.get())
    }

    @Test
    fun `start aborts after shutdown when stopping remains active`() = runTest {
        val shutdown = Job()
        val fixture = fixture()
        fixture.shutdownJobRef.set(shutdown)
        fixture.stopping.set(true)

        fixture.coordinator.start()
        runCurrent()
        shutdown.complete()
        runCurrent()

        assertEquals(0, fixture.startSequenceCalls)
        assertEquals(false, fixture.starting.get())
        assertEquals(false, fixture.restartInProgress.get())
    }

    @Test
    fun `start while stopping active skips sequence and still drops in-flight start flag`() = runTest {
        val fixture = fixture()
        fixture.stopping.set(true)

        fixture.coordinator.start()
        runCurrent()

        assertEquals(0, fixture.closeStaleTunCalls)
        assertEquals(0, fixture.killswitchReleasedCalls)
        assertEquals(0, fixture.loadCalls)
        assertEquals(0, fixture.startSequenceCalls)
        assertEquals(false, fixture.starting.get())
    }

    @Test
    fun `external vpn delays start sequence without blocking preflight side effects`() = runTest {
        val fixture = fixture(externalVpnActive = true, externalVpnReleaseDelayMs = 50L)

        fixture.coordinator.start()
        runCurrent()

        assertEquals(1, fixture.closeStaleTunCalls)
        assertEquals(1, fixture.killswitchReleasedCalls)
        assertEquals(1, fixture.loadCalls)
        assertEquals(0, fixture.startSequenceCalls)

        advanceTimeBy(49L)
        runCurrent()
        assertEquals(0, fixture.startSequenceCalls)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, fixture.startSequenceCalls)
    }

    @Test
    fun `close stale tun and load library exceptions do not prevent start`() = runTest {
        val fixture = fixture(
            closeStaleTun = { error("close failed") },
            loadTunnelLibrary = { error("load failed") },
        )

        fixture.coordinator.start()
        runCurrent()

        assertEquals(1, fixture.startSequenceCalls)
        assertEquals(false, fixture.starting.get())
    }

    private fun TestScope.fixture(
        externalVpnActive: Boolean = false,
        externalVpnReleaseDelayMs: Long = 10L,
        closeStaleTun: () -> Unit = {},
        loadTunnelLibrary: () -> Unit = {},
        acquireRuntime: suspend () -> Boolean = { true },
        onShutdownCancelled: () -> Unit = {},
        startSequence: suspend () -> Unit = {},
    ): Fixture {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val fixture = Fixture(scope)
        fixture.coordinator = OzeroVpnServiceStartCoordinator(
            deps = OzeroVpnServiceStartCoordinator.Dependencies(
                scope = scope,
                startJobRef = fixture.startJobRef,
                shutdownJobRef = fixture.shutdownJobRef,
                starting = fixture.starting,
                stopping = fixture.stopping,
                stopSignal = fixture.stopSignal,
                runtimeConfigRestartCancelled = fixture.restartCancelled,
                runtimeConfigRestartInProgress = fixture.restartInProgress,
                shutdownJoinTimeoutMs = 100L,
                externalVpnReleaseDelayMs = externalVpnReleaseDelayMs,
                closeStaleTun = {
                    fixture.closeStaleTunCalls++
                    runCatching { closeStaleTun() }
                },
                onKillswitchReleased = { fixture.killswitchReleasedCalls++ },
                logActiveExternalVpn = { externalVpnActive },
                loadTunnelLibrary = {
                    fixture.loadCalls++
                    runCatching { loadTunnelLibrary() }
                },
                isTunnelLibraryLoaded = { true },
                acquireRuntime = acquireRuntime,
                onShutdownCancelled = onShutdownCancelled,
                startSequence = { explicit ->
                    fixture.explicitStarts.add(explicit)
                    fixture.startSequenceCalls++
                    startSequence()
                },
            ),
        )
        return fixture
    }

    private class Fixture(
        val scope: CoroutineScope,
    ) {
        val startJobRef = AtomicReference<Job?>()
        val shutdownJobRef = AtomicReference<Job?>()
        val starting = AtomicBoolean(false)
        val stopping = AtomicBoolean(false)
        val stopSignal = AtomicBoolean(false)
        val restartCancelled = AtomicBoolean(false)
        val restartInProgress = AtomicBoolean(false)
        var closeStaleTunCalls = 0
        var killswitchReleasedCalls = 0
        var loadCalls = 0
        var startSequenceCalls = 0
        val explicitStarts = mutableListOf<Boolean>()
        lateinit var coordinator: OzeroVpnServiceStartCoordinator
    }
}
