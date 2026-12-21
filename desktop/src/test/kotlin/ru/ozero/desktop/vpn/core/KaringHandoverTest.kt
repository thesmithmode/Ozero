package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverTest {
    private val karing = DesktopVpnRouteOwner("tun0", "Karing Tunnel")
    private val conflict = DesktopEngineStartOutcome.Failed(
        cleanupComplete = true,
        message = "conflict",
        errorCode = "ROUTE_CONFLICT",
        conflictInterface = "tun0",
        conflictOwner = "karingService",
    )

    @Test
    fun `automatic and proxy attempts never send commands`() = runBlocking {
        val handover = KaringHandover({ setOf(karing) }, { error("unexpected command") }, { true })
        assertEquals(conflict, handover.start(false, true) { conflict })
        assertEquals(conflict, handover.start(true, false) { conflict })
    }

    @Test
    fun `unknown or changed owner cannot be disconnected`() = runBlocking {
        val handover = KaringHandover(
            { setOf(DesktopVpnRouteOwner("tun1", "Other VPN")) },
            { error("unexpected command") },
            { false },
        )
        assertEquals(conflict, handover.start(true, true) { conflict })
        val unknown = conflict.copy(conflictOwner = null)
        assertEquals(unknown, handover.start(true, true) { unknown })
    }

    @Test
    fun `Windows preflight requires an identifiable Karing tunnel`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val routes = ArrayDeque(listOf(setOf(karing), setOf(karing), emptySet(), emptySet()))
        val handover = KaringHandover({ routes.removeFirst() }, { commands += it; true }, { true }, {})
        var starts = 0
        assertEquals(DesktopEngineStartOutcome.Started, handover.start(true, true) {
            starts++
            DesktopEngineStartOutcome.Started
        })
        assertEquals(1, starts)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(true, false))
        assertEquals(listOf(false), commands)
        val unknown = KaringHandover(
            { setOf(DesktopVpnRouteOwner("tun0", "Wintun Tunnel")) },
            { error("unexpected command") },
            { true },
            {},
        )
        assertEquals(DesktopEngineStartOutcome.Started, unknown.start(true, true) { DesktopEngineStartOutcome.Started })
    }

    @Test
    fun `incomplete retry cleanup never reconnects Karing`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val routes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet()))
        val handover = KaringHandover({ routes.removeFirst() }, { commands += it; true }, { false }, {})
        var attempts = 0
        val result = handover.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Failed(false, "cleanup pending")
        }
        assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `clean failed retry restores once only when routes are clear`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val routes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet(), emptySet()))
        val handover = KaringHandover({ routes.removeFirst() }, { commands += it; true }, { false }, {})
        var attempts = 0
        handover.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Failed(true, "failed")
        }
        assertEquals(listOf(false, true), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancel before retry never starts or reconnects`() {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            { setOf(karing) },
            { commands += it; true },
            { false },
            { throw CancellationException("cancelled") },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { handover.start(true, true) { conflict } }
        }
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `another coroutine cannot restore a successful handover lease`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val routes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet(), emptySet()))
        val handover = KaringHandover({ routes.removeFirst() }, { commands += it; true }, { false }, {})
        var attempts = 0
        handover.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Started
        }
        assertEquals(KaringRestoreResult.SKIPPED, async { handover.finish(false, true) }.await())
        assertEquals(KaringRestoreResult.RESTORED, handover.finish(false, true))
        assertEquals(listOf(false, true), commands)
    }

    @Test
    fun `failed restore is reported and competing routes prevent restore`() = runBlocking {
        val routes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet(), setOf(karing)))
        val handover = KaringHandover({ routes.removeFirst() }, { !it }, { false }, {})
        var attempts = 0
        handover.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Started
        }
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        val failedRoutes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet(), emptySet()))
        val failing = KaringHandover({ failedRoutes.removeFirst() }, { !it }, { false }, {})
        attempts = 0
        failing.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Started
        }
        assertEquals(KaringRestoreResult.FAILED, failing.finish(false, true))
    }
}
