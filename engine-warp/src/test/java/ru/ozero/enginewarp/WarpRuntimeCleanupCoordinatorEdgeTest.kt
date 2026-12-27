package ru.ozero.enginewarp

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class WarpRuntimeCleanupCoordinatorEdgeTest {

    @Test
    fun `failed or unfinished cleanup does not confirm stop for automatic retry`() = runTest {
        val delegate = FakeWarpSdkBridge()
        val bridge = object : WarpSdkBridge by delegate {
            override suspend fun stopProxy(): Unit = error("stop failed")
        }
        val coordinator = WarpRuntimeCleanupCoordinator(bridge, backgroundScope, WarpRuntimeControl())
        coordinator.stopRuntime()
        assertFalse(coordinator.isStoppedForRetry())
        assertEquals(1, delegate.detachCalls)
    }

    @Test
    fun `overlapping stops share cleanup even if first caller cancels and restart waits for detach`() = runTest {
        val bridge = FakeWarpSdkBridge(stopProxyDelayMs = 30)
        val coordinator = WarpRuntimeCleanupCoordinator(bridge, backgroundScope, WarpRuntimeControl())

        val first = async { coordinator.stopRuntime() }
        val second = async { coordinator.stopRuntime() }
        testScheduler.runCurrent()
        first.cancel()
        assertEquals(1, bridge.stopProxyCalls)
        assertEquals(0, bridge.detachCalls)
        assertTrue(coordinator.awaitPreviousCleanup())
        first.join()
        second.await()

        assertTrue(first.isCancelled)
        assertEquals(1, bridge.detachCalls)
        assertEquals(0, bridge.forceTerminateCalls)
        assertTrue(coordinator.awaitPreviousCleanup())
        coordinator.stopRuntime()
        assertEquals(2, bridge.stopProxyCalls)
        assertEquals(2, bridge.detachCalls)
    }

    @Test
    fun `restart releases stalled stop through forced termination and waits for detach`() = runTest {
        val bridge = FakeWarpSdkBridge(blockStopUntilForceTermination = true)
        val coordinator = WarpRuntimeCleanupCoordinator(
            bridge,
            backgroundScope,
            WarpRuntimeControl(startCleanupWaitMs = 5L),
        )

        val stop = async { coordinator.stopRuntime() }
        testScheduler.runCurrent()
        assertTrue(coordinator.awaitPreviousCleanup())
        assertEquals(1, bridge.forceTerminateCalls)
        assertEquals(1, bridge.detachCalls)
        stop.await()
        assertEquals(1, bridge.stopProxyCalls)
    }

    @Test
    fun `failed proxy shutdown still detaches and releases descriptor ownership`() = runTest {
        val delegate = FakeWarpSdkBridge()
        val bridge = object : WarpSdkBridge by delegate {
            override suspend fun stopProxy(): Unit = error("proxy already gone")
        }
        val closed = mutableListOf<Int>()
        val coordinator = WarpRuntimeCleanupCoordinator(
            bridge,
            backgroundScope,
            WarpRuntimeControl(rawFdCloser = {
                closed.add(it)
                error("already closed")
            }),
        )

        coordinator.ownTunFd(17)
        coordinator.closeOwnedTunFd()
        coordinator.closeOwnedTunFd()
        coordinator.stopRuntime()

        assertEquals(listOf(17), closed)
        assertEquals(-1, coordinator.currentTunFd())
        assertEquals(1, delegate.detachCalls)
        assertTrue(coordinator.awaitPreviousCleanup())
    }

    @Test
    fun `taking ownership of the same fd does not close it`() = runTest {
        val closed = mutableListOf<Int>()
        val coordinator = WarpRuntimeCleanupCoordinator(
            sdkBridge = FakeWarpSdkBridge(),
            scope = backgroundScope,
            control = WarpRuntimeControl(rawFdCloser = closed::add),
        )

        coordinator.ownTunFd(17)
        coordinator.ownTunFd(17)

        assertEquals(17, coordinator.currentTunFd())
        assertEquals(emptyList(), closed)
    }

    @Test
    fun `failed descriptor close remains unconfirmed after runtime cleanup`() = runTest {
        val coordinator = WarpRuntimeCleanupCoordinator(
            FakeWarpSdkBridge(), backgroundScope,
            WarpRuntimeControl(rawFdCloser = { error("close failed") }),
        )
        coordinator.ownTunFd(17)
        coordinator.closeOwnedTunFd()
        coordinator.stopRuntime()
        assertFalse(coordinator.isStoppedForRetry())
    }

    @Test
    fun `closing owned fd resets ownership and repeated close is harmless`() = runTest {
        val closed = mutableListOf<Int>()
        val coordinator = WarpRuntimeCleanupCoordinator(
            sdkBridge = FakeWarpSdkBridge(),
            scope = backgroundScope,
            control = WarpRuntimeControl(rawFdCloser = closed::add),
        )

        coordinator.ownTunFd(23)
        coordinator.closeOwnedTunFd()
        coordinator.closeOwnedTunFd()

        assertEquals(listOf(23), closed)
        assertEquals(-1, coordinator.currentTunFd())
    }

    @Test
    fun `replacing fd closes only the previously owned descriptor`() = runTest {
        val closed = mutableListOf<Int>()
        val coordinator = WarpRuntimeCleanupCoordinator(
            sdkBridge = FakeWarpSdkBridge(),
            scope = backgroundScope,
            control = WarpRuntimeControl(rawFdCloser = closed::add),
        )

        coordinator.ownTunFd(31)
        coordinator.ownTunFd(32)

        assertEquals(listOf(31), closed)
        assertEquals(32, coordinator.currentTunFd())
    }
}
