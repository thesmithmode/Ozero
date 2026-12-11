package ru.ozero.enginewarp

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class WarpRuntimeCleanupCoordinatorEdgeTest {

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
