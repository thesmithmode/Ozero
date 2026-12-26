package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverPreflightBoundaryTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing", 7)
    private val conflict = DesktopEngineStartOutcome.Failed(
        cleanupComplete = true,
        message = "conflict",
        errorCode = "ROUTE_CONFLICT",
        conflictInterface = "tun0",
        conflictOwner = "karing",
    )

    @Test
    fun `unknown or ambiguous local evidence reaches authoritative startup without automatic handover`() = runBlocking {
        val observations = listOf<() -> Set<DesktopVpnRouteOwner>?>(
            { null },
            { error("Local inspection unavailable") },
            { setOf(route, DesktopVpnRouteOwner("tun1", "Other")) },
        )
        for (observe in observations) {
            val handover = KaringHandover(
                linuxPreflight = { error("Unexpected authorization") },
                snapshot = observe,
                send = { error("Unexpected command") },
                windows = { false },
            )
            var starts = 0
            val result = handover.start(true, true) {
                starts++
                conflict
            }
            assertEquals(conflict, result)
            assertEquals(1, starts)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        }
    }

    @Test
    fun `a later engine conflict cannot authorize a previously unverified Linux owner`() = runBlocking {
        var checks = 0
        var starts = 0
        val handover = KaringHandover(
            linuxPreflight = { if (++checks == 1) null else route },
            snapshot = { setOf(route) },
            send = { error("Unverified owner must not be disconnected") },
            windows = { false },
        )
        val result = handover.start(true, true, expectedRoute = route) {
            starts++
            conflict
        }
        assertEquals(conflict, result)
        assertEquals(1, starts)
        assertEquals(1, checks)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `preflight cancellation propagates without dispatching commands`() {
        val handover = KaringHandover(
            linuxPreflight = { throw CancellationException("cancelled") },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { handover.start(true, true) { error("Unexpected start") } }
        }
    }

    @Test
    fun `registered handover cancellation during preflight releases registration`() = runBlocking {
        val handover = KaringHandover(
            linuxPreflight = {
                assertFalse(cancelKaringHandover("other"))
                assertTrue(cancelKaringHandover("FPTN"))
                route
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = startWithKaringHandover(true, true, "FPTN", handover = handover) {
            error("Unexpected start")
        }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertFalse(cancelCurrentKaringHandover())
    }

    @Test
    fun `changed Linux verification cannot disconnect a different interface`() = runBlocking {
        var verifications = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (verifications++ == 0) route else route.copy(interfaceName = "tun1")
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
        assertEquals("tun0", result.conflictInterface)
        assertEquals(2, verifications)
    }

    @Test
    fun `replacement on the same interface during final verification is not disconnected`() = runBlocking {
        val initial = route.copy(interfaceIndex = 7)
        val replacement = route.copy(interfaceIndex = 8)
        var current = initial
        var verifications = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (++verifications == 2) current = replacement
                route
            },
            snapshot = { setOf(current) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(true, true) { error("Unexpected startup") }
        assertEquals("tun0", (result as DesktopEngineStartOutcome.Failed).conflictInterface)
        assertEquals(2, verifications)
    }

    @Test
    fun `replacement between registration and preflight is not disconnected`() = runBlocking {
        val initial = route.copy(interfaceIndex = 7)
        val replacement = route.copy(interfaceIndex = 8)
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { setOf(replacement) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(true, true, expectedRoute = initial) { error("Unexpected startup") }
        assertEquals(
            "VPN изменился во время подготовки подключения.",
            (result as DesktopEngineStartOutcome.Failed).message,
        )
    }

    @Test
    fun `matching indexed route accepts privileged Linux owner with the same index`() = runBlocking {
        val indexed = route.copy(displayName = "tun0")
        val commands = mutableListOf<Boolean>()
        var verifications = 0
        var starts = 0
        val handover = KaringHandover(
            linuxPreflight = {
                verifications++
                route
            },
            snapshot = { if (commands.isEmpty()) setOf(indexed) else emptySet() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
        )
        val result = handover.start(true, true, expectedRoute = indexed) {
            starts++
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, result)
        assertEquals(2, verifications)
        assertEquals(1, starts)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(true, true))
    }

    @Test
    fun `missing or invalid Linux identity cannot grant consent even if both observations agree`() = runBlocking {
        for (index in listOf(null, 0, -1)) {
            val unindexed = route.copy(interfaceIndex = index)
            for (local in listOf(route, unindexed)) {
                val handover = KaringHandover(
                    linuxPreflight = { unindexed },
                    snapshot = { setOf(local) },
                    send = { error("Unexpected command") },
                    windows = { false },
                )
                val result = handover.start(true, true, expectedRoute = local) { error("Unexpected startup") }
                assertEquals("manual", (result as DesktopEngineStartOutcome.Failed).handoverManager)
                assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
            }
        }
    }

    @Test
    fun `expected owner requires a fresh preflight before starting`() = runBlocking {
        for ((consent, systemVpn) in listOf(false to true, true to false, false to false)) {
            val handover = KaringHandover(
                linuxPreflight = { error("Unexpected authorization") },
                snapshot = { error("Unexpected route lookup") },
                send = { error("Unexpected command") },
                windows = { false },
            )
            val result = handover.start(consent, systemVpn, expectedRoute = route) {
                error("Unexpected startup")
            } as DesktopEngineStartOutcome.Failed
            assertEquals("VPN изменился во время подготовки подключения.", result.message)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, systemVpn))
        }
    }

    @Test
    fun `failed preparation never disconnects Karing`() = runBlocking {
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { setOf(route) },
            send = { error("Preparation failure must not disconnect Karing") },
            windows = { false },
        )
        val failed = DesktopEngineStartOutcome.Failed(true, "refresh unavailable")
        val result = handover.start(true, true, prepareBeforeHandover = { failed }) {
            error("Unexpected startup")
        }
        assertEquals(failed, result)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `preparation rechecks Karing ownership before disconnect`() = runBlocking {
        var current = route
        var preparations = 0
        val handover = KaringHandover(
            linuxPreflight = { current },
            snapshot = { setOf(current) },
            send = { error("Changed owner must not be disconnected") },
            windows = { false },
        )
        val result = handover.start(
            true,
            true,
            expectedRoute = route,
            prepareBeforeHandover = {
                preparations++
                current = route.copy(interfaceIndex = 8)
                null
            },
        ) { error("Unexpected startup") }
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertEquals(1, preparations)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation during final owner verification never dispatches and releases ownership`() = runBlocking {
        var verifications = 0
        var cancelled = false
        val handover = KaringHandover(
            linuxPreflight = {
                if (++verifications == 2) cancelled = true
                route
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )

        val result = handover.start(true, true, isCancelled = { cancelled }) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(2, verifications)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(false, false) { DesktopEngineStartOutcome.Started },
        )
    }

    @Test
    fun `failure during final owner verification releases ownership without disconnect`() = runBlocking {
        var verifications = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (++verifications == 2) throw IllegalStateException("Owner unavailable")
                route
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )

        val result = handover.start(true, true) { error("Unexpected startup") } as DesktopEngineStartOutcome.Failed
        assertEquals("ROUTING_POLICY_UNVERIFIED", result.errorCode)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(false, false) { DesktopEngineStartOutcome.Started },
        )
    }

    @Test
    fun `waiting rejection and failed disconnect never retry startup`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            snapshot = { setOf(route) },
            send = {
                commands += it
                false
            },
            windows = { false },
            pause = {},
        )
        val cancelled = handover.start(
            true,
            true,
            onWaiting = { false },
        ) { conflict }
        assertEquals(DesktopEngineStartOutcome.Cancelled, cancelled)
        val result = handover.start(true, true) { conflict } as DesktopEngineStartOutcome.Failed
        assertEquals(
            "Не удалось отправить команду отключения Karing. Включите System Scheme Call и проверьте ассоциацию karing://.",
            result.message,
        )
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `unknown route observation resets consecutive disconnect confirmation`() = runBlocking {
        val observations = ArrayDeque<Set<DesktopVpnRouteOwner>?>(
            listOf(setOf(route), emptySet(), null, emptySet(), setOf(route), emptySet(), emptySet()),
        )
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            snapshot = { observations.removeFirst() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
        )
        var attempts = 0
        val result = handover.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, result)
        assertEquals(2, attempts)
        assertEquals(true, observations.isEmpty())
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(true, false))
    }
}
