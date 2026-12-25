package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverRestoreExceptionTest {
    @Test
    fun `a different owner appearing during disconnect prevents reconnect`() = runBlocking {
        val route = DesktopVpnRouteOwner("tun0", "karing", 7)
        val other = DesktopVpnRouteOwner("tun1", "other")
        var observed = route
        var cancelled = false
        var waits = 0
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { setOf(observed) },
            send = { connect ->
                commands += connect
                if (!connect) cancelled = true
                true
            },
            windows = { false },
            pause = {},
            restorePause = {
                waits++
                observed = other
            },
        )
        val conflict = DesktopEngineStartOutcome.Failed(true, "conflict", "ROUTE_CONFLICT", "tun0", "karing")
        val result = handover.start(true, true, isCancelled = { cancelled }) { conflict }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(1, waits)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `restore inspection failure after cancellation notifies once and releases ownership`() = runBlocking {
        val route = DesktopVpnRouteOwner("tun0", "karing")
        var disconnected = false
        var cancelled = false
        var notifications = 0
        var starts = 0
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = {
                if (cancelled) error("private snapshot failure")
                if (disconnected) emptySet() else setOf(route)
            },
            send = {
                commands += it
                disconnected = true
                true
            },
            windows = { false },
            pause = { cancelled = true },
            restorePause = {},
        )
        val conflict = DesktopEngineStartOutcome.Failed(true, "conflict", "ROUTE_CONFLICT", "tun0", "karing")
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            handover.start(true, true, isCancelled = { cancelled }, onRestoreFailed = { notifications++ }) {
                starts++
                conflict
            },
        )
        assertEquals(1, starts)
        assertEquals(1, notifications)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `restore failures release ownership and never repeat the reconnect`() = runBlocking {
        for (failure in listOf("snapshot-before", "send", "snapshot-after", "pause")) {
            assertRestoreFailure(failure)
        }
    }

    private suspend fun assertRestoreFailure(failure: String) {
        val route = DesktopVpnRouteOwner("tun0", "karing")
        var disconnected = false
        var restoring = false
        var reconnect = false
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = {
                if (restoring && failure == "snapshot-before") error("private snapshot failure")
                if (reconnect && failure == "snapshot-after") error("private snapshot failure")
                if (disconnected) emptySet() else setOf(route)
            },
            send = { connect ->
                commands += connect
                if (connect && failure == "send") error("private send failure")
                if (connect) reconnect = true else disconnected = true
                true
            },
            windows = { false },
            pause = {},
            restorePause = { if (failure == "pause") error("private pause failure") },
        )
        var starts = 0
        val conflict = DesktopEngineStartOutcome.Failed(true, "conflict", "ROUTE_CONFLICT", "tun0", "karing")
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true) {
                if (starts++ == 0) conflict else DesktopEngineStartOutcome.Started
            },
        )
        restoring = true
        assertEquals(KaringRestoreResult.FAILED, handover.finish(false, true))
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        assertEquals(if (failure == "snapshot-before") listOf(false) else listOf(false, true), commands)
    }
}
