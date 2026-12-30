package ru.ozero.commonvpn

import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineWatchdogCoordinatorCoverageTest : EngineWatchdogFixture() {
    @Test
    fun `peer watchdog recovers after peers disappear after first peer`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 1), EngineStats(activeConnections = 0)),
            recoverResults = listOf(EnginePlugin.RecoverResult.Success),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_TIMEOUT_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog not supported stops retrying after threshold`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 1), EngineStats(activeConnections = 0)),
            recoverResults = listOf(EnginePlugin.RecoverResult.NotSupported),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_TIMEOUT_MS * 2)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog recovers before first peer when policy allows it`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 0)),
            recoverResults = listOf(EnginePlugin.RecoverResult.Failed("still offline")),
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = true,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog retries failed recovery attempts until success`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 0)),
            recoverResults = listOf(
                EnginePlugin.RecoverResult.Failed("first"),
                EnginePlugin.RecoverResult.Failed("second"),
                EnginePlugin.RecoverResult.Success,
            ),
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = true,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_RECOVER_GRACE_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_RECOVER_GRACE_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_RECOVER_GRACE_MS - 1)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(3, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog ignores zero peers before first peer by default`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 0)),
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = false,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS * 3)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `startPeerWatchdog with missing plugin is no-op`() = runTest {
        val plugin = FakeWatchdogPlugin(id = EngineId.WARP)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(EngineId.BYEDPI),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        watchdog.startPeerWatchdog(EngineId.BYEDPI)
        advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
        runCurrent()
        advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_TIMEOUT_MS)
        runCurrent()

        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `restarting peer and stagnation watchdogs cancels previous jobs`() = runTest {
        val plugin = FakeWatchdogPlugin(id = EngineId.BYEDPI)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        watchdog.startPeerWatchdog(plugin.id)
        val firstPeer = watchdog.currentJob("peerWatchJobRef")
        watchdog.startPeerWatchdog(plugin.id)
        watchdog.startStagnationWatchdog(plugin.id)
        val firstStagnation = watchdog.currentJob("stagnationWatchJobRef")
        watchdog.startStagnationWatchdog(plugin.id)

        assertTrue(firstPeer.isCancelled)
        assertTrue(firstStagnation.isCancelled)
        watchdog.cancelWatchers()
    }

    @Test
    fun `peer watchdog converts recover exception into failed retry`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 1), EngineStats(activeConnections = 0)),
            recoverThrows = true,
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = false,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS * 2)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog swallows stats failure`() = runTest {
        val plugin = FakeWatchdogPlugin(statsThrows = true)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(0, plugin.recoverCalls)
    }
}
