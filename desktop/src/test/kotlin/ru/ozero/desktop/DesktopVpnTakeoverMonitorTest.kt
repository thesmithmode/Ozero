package ru.ozero.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

class DesktopVpnTakeoverMonitorTest {
    private val first = DesktopVpnRouteOwner("tun1", "First VPN")
    private val second = DesktopVpnRouteOwner("tun2", "Second VPN")
    private val third = DesktopVpnRouteOwner("tun3", "Third VPN")

    @Test
    fun `first observation after startup confirms a replacement against the saved baseline`() = runBlocking {
        var yields = 0
        var pauses = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { setOf(second) },
            pause = { pauses++ },
            isCurrentOwner = { true },
            onTakeover = { yields++ },
            baseline = setOf(first),
        )
        monitor.onNetworkChange()
        assertEquals(1, yields)
        assertEquals(1, pauses)
    }

    @Test
    fun `failed startup inspection does not absorb the first later owner`() = runBlocking {
        val snapshots = ArrayDeque<Set<DesktopVpnRouteOwner>?>(listOf(null, setOf(first), setOf(first)))
        var yields = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { snapshots.removeFirst() },
            pause = {},
            isCurrentOwner = { true },
            onTakeover = { yields++ },
            baseline = emptySet(),
        )
        monitor.onNetworkChange()
        monitor.onNetworkChange()
        assertEquals(1, yields)
    }

    @Test
    fun `confirmed takeover yields only once`() = runBlocking {
        val snapshots = ArrayDeque(listOf(emptySet(), setOf(first), setOf(first)))
        var pauses = 0
        var yields = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { snapshots.removeFirst() },
            pause = { pauses++ },
            isCurrentOwner = { true },
            onTakeover = { yields++ },
        )
        monitor.onNetworkChange()
        monitor.onNetworkChange()
        monitor.onNetworkChange()
        assertEquals(1, pauses)
        assertEquals(1, yields)
        assertEquals(0, snapshots.size)
    }

    @Test
    fun `unavailable confirmation and changing routes never yield`() = runBlocking {
        val snapshots = ArrayDeque<Set<DesktopVpnRouteOwner>?>(
            listOf(null, emptySet(), setOf(first), null, setOf(first), setOf(second), setOf(third)),
        )
        var pauses = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { snapshots.removeFirst() },
            pause = { pauses++ },
            isCurrentOwner = { true },
            onTakeover = { error("Unconfirmed route must not be yielded") },
        )
        repeat(4) { monitor.onNetworkChange() }
        assertEquals(3, pauses)
        assertEquals(0, snapshots.size)
    }

    @Test
    fun `replacement connection cannot be disconnected by stale confirmation`() = runBlocking {
        val snapshots = ArrayDeque(listOf(emptySet(), setOf(first), setOf(first), setOf(first)))
        var current = true
        var yields = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { snapshots.removeFirst() },
            pause = { current = false },
            isCurrentOwner = { current },
            onTakeover = { yields++ },
        )
        monitor.onNetworkChange()
        monitor.onNetworkChange()
        assertEquals(0, yields)
        current = true
        monitor.onNetworkChange()
        assertEquals(1, yields)
    }

    @Test
    fun `same engine reconnect invalidates a pending takeover confirmation`() = runBlocking {
        val original = DesktopTakeoverBaseline("byedpi", null, emptySet())
        var current = original
        var yields = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { setOf(first) },
            pause = { current = DesktopTakeoverBaseline("byedpi", null, emptySet()) },
            isCurrentOwner = { isCurrentTakeoverGeneration(original, current) },
            onTakeover = { yields++ },
            baseline = emptySet(),
        )
        monitor.onNetworkChange()
        assertEquals(0, yields)
    }

    @Test
    fun `unverified standalone WARP detects a foreign route but never yields a replacement generation`() = runBlocking {
        val snapshot = DesktopWarpConnection.Snapshot(
            state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
            operationPending = false,
            errorMessage = null,
            activeProfileName = null,
            peerHandshakeConfirmed = false,
            receivedBytes = null,
            sentBytes = null,
            sessionPresent = true,
        )
        val original = DesktopTakeoverBaseline("warp", null, emptySet(), warpGeneration = 1)
        var generation = 1L
        var yields = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { setOf(first) },
            pause = { generation = 2 },
            isCurrentOwner = { standaloneWarpTakeoverOwner(snapshot, generation, original) == "warp" },
            onTakeover = { yields++ },
            baseline = original.routes,
        )
        monitor.onNetworkChange()
        assertEquals(0, yields)

        val replacement = DesktopTakeoverBaseline("warp", null, emptySet(), warpGeneration = generation)
        val replacementMonitor = DesktopVpnTakeoverMonitor(
            snapshot = { setOf(first) },
            pause = {},
            isCurrentOwner = { standaloneWarpTakeoverOwner(snapshot, generation, replacement) == "warp" },
            onTakeover = { yields++ },
            baseline = replacement.routes,
        )
        replacementMonitor.onNetworkChange()
        assertEquals(1, yields)
    }

    @Test
    fun `cancelled confirmation never yields`() {
        var reads = 0
        var yields = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { if (reads++ == 0) emptySet() else setOf(first) },
            pause = { throw CancellationException("Monitor stopped") },
            isCurrentOwner = { true },
            onTakeover = { yields++ },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking {
                monitor.onNetworkChange()
                monitor.onNetworkChange()
            }
        }
        assertEquals(2, reads)
        assertEquals(0, yields)
    }
}
