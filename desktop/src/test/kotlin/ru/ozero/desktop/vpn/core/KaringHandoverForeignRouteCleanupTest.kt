package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverForeignRouteCleanupTest {
    private val karing = DesktopVpnRouteOwner("tun0", "Karing", 7)
    private val foreign = DesktopVpnRouteOwner("tun1", "Other")

    @Test
    fun `cancellation after disconnect does not reconnect over a foreign route`() = runBlocking {
        var dispatched = false
        var cancelled = false
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { karing },
            snapshot = {
                if (dispatched) {
                    cancelled = true
                    setOf(foreign)
                } else {
                    setOf(karing)
                }
            },
            send = {
                commands += it
                dispatched = true
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )

        val result = handover.start(true, true, isCancelled = { cancelled }) {
            error("Unexpected startup")
        }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `unverified pending route is left untouched after cancellation`() = runBlocking {
        var dispatched = false
        var cancelled = false
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { if (dispatched) null else karing },
            snapshot = {
                if (dispatched) cancelled = true
                setOf(karing)
            },
            send = {
                commands += it
                dispatched = true
                true
            },
            windows = { false },
            pause = {},
            restorePause = { error("Unverified owner must not be awaited") },
        )

        val result = handover.start(true, true, isCancelled = { cancelled }) {
            error("Unexpected startup")
        }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }
}
