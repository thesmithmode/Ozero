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
    private val karing = DesktopVpnRouteOwner("tun0", "karing", 7)
    private val conflict = DesktopEngineStartOutcome.Failed(
        cleanupComplete = true,
        message = "conflict",
        errorCode = "ROUTE_CONFLICT",
        conflictInterface = "tun0",
        conflictOwner = "karingService",
    )

    @Test
    fun `cancellation belongs only to the registered attempt`() {
        val registry = KaringCancellationRegistry()
        val first = KaringCancellationRegistry.Attempt("masque")
        val next = KaringCancellationRegistry.Attempt("masque")
        assertEquals(true, registry.register(first))
        assertEquals(false, registry.cancel("other"))
        assertEquals(true, registry.cancel("masque"))
        assertEquals(true, first.cancelled.get())
        registry.release(first)
        assertEquals(true, registry.register(next))
        registry.release(first)
        assertEquals(false, next.cancelled.get())
        assertEquals(true, registry.cancel("masque"))
        registry.release(next)
        assertEquals(false, registry.cancel("masque"))
    }

    @Test
    fun `registry rejects competing attempts and repeated cancellation`() {
        val registry = KaringCancellationRegistry()
        val first = KaringCancellationRegistry.Attempt("warp")
        val second = KaringCancellationRegistry.Attempt("masque")
        assertEquals(false, registry.cancelCurrent())
        assertEquals(true, registry.register(first))
        assertEquals(true, registry.register(first))
        assertEquals(false, registry.register(second))
        registry.release(second)
        assertEquals(true, registry.cancelCurrent())
        assertEquals(false, registry.cancelCurrent())
        assertEquals(false, registry.cancel("warp"))
        registry.release(first)
        assertEquals(true, registry.register(second))
        assertEquals(false, second.cancelled.get())
        registry.release(second)
    }

    @Test
    fun `handover releases cancellation registration before retry`() = runBlocking {
        val events = mutableListOf<String>()
        val routes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet()))
        val handover = KaringHandover(
            snapshot = { routes.removeFirst() },
            send = { true },
            windows = { false },
            pause = {},
        )
        var attempts = 0
        handover.start(
            true, true,
            onWaiting = {
                events += "waiting"
                true
            },
            onStarting = { events += "starting" },
        ) {
            events += "start"
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Started
        }
        assertEquals(listOf("starting", "start", "waiting", "starting", "start"), events)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }

    @Test
    fun `automatic and proxy attempts never send commands`() = runBlocking {
        val handover = KaringHandover(
            snapshot = { setOf(karing) },
            send = { error("unexpected command") },
            windows = { true },
        )
        assertEquals(conflict, handover.start(false, true) { conflict })
        assertEquals(conflict, handover.start(true, false) { conflict })
    }

    @Test
    fun `Linux preflight disconnects before starting the engine`() = runBlocking {
        val events = mutableListOf<String>()
        val route = DesktopVpnRouteOwner("tun0", "tun0", 7)
        val routes = ArrayDeque(listOf(setOf(route), setOf(route), emptySet(), emptySet()))
        val handover = KaringHandover(
            linuxPreflight = {
                events += "verify"
                route.copy(displayName = "karing")
            },
            snapshot = { routes.removeFirst() },
            send = {
                events += if (it) "connect" else "disconnect"
                true
            },
            windows = { false },
            pause = {},
        )
        val result = handover.start(true, true) {
            events += "start"
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, result)
        assertEquals(listOf("verify", "verify", "disconnect", "start"), events)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }

    @Test
    fun `Linux authorization failure does not start or retry`() = runBlocking {
        val handover = KaringHandover(
            linuxPreflight = {
                throw ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException("denied", errorCode = "POLKIT_CANCELLED")
            },
            snapshot = { setOf(karing) },
            send = { error("unexpected command") },
            windows = { false },
        )
        val result = handover.start(true, true) { error("unexpected start") }
        val failure = result as DesktopEngineStartOutcome.Failed
        assertEquals("ROUTING_POLICY_UNVERIFIED", failure.errorCode)
        assertEquals(true, failure.message.contains("отменён"))
    }

    @Test
    fun `Linux preflight is skipped without explicit tunnel consent`() = runBlocking {
        val handover = KaringHandover(
            linuxPreflight = { error("unexpected authorization") },
            snapshot = { error("unexpected route lookup") },
            send = { error("unexpected command") },
            windows = { false },
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(false, true) { DesktopEngineStartOutcome.Started },
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, false) { DesktopEngineStartOutcome.Started },
        )
    }

    @Test
    fun `delayed disconnect is observed before retry`() = runBlocking {
        var polls = 0
        var pauses = 0
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            snapshot = { if (polls++ < 4) setOf(karing) else emptySet() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = { pauses++ },
        )
        var starts = 0
        val result = handover.start(true, true) {
            if (starts++ == 0) conflict else DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, result)
        assertEquals(true, pauses > 2)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }

    @Test
    fun `instant pauses cannot loop indefinitely and competing routes prevent restoration`() = runBlocking {
        var polls = 0
        val commands = mutableListOf<Boolean>()
        val other = DesktopVpnRouteOwner("tun1", "other")
        val handover = KaringHandover(
            snapshot = { if (polls++ < 14) setOf(karing) else setOf(other) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
        )
        val result = handover.start(true, true) { conflict }
        assertEquals(true, result is DesktopEngineStartOutcome.Failed)
        assertEquals(listOf(false), commands)
        assertEquals(true, polls <= 18)
    }

    @Test
    fun `cancellation after disconnect restores only after routes clear`() = runBlocking {
        var cancelled = false
        var polls = 0
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (commands.lastOrNull() == true || polls++ < 4) setOf(karing) else emptySet() },
            send = {
                commands += it
                cancelled = cancelled || !it
                true
            },
            windows = { false },
            pause = {},
        )
        assertEquals(DesktopEngineStartOutcome.Cancelled, handover.start(true, true, { cancelled }) { conflict })
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `external cancellation prevents disconnect and retry`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        var cancelled = true
        val routes = ArrayDeque(listOf(setOf(karing), emptySet()))
        val handover = KaringHandover(
            snapshot = { if (commands.lastOrNull() == true) setOf(karing) else routes.removeFirst() },
            send = { connect ->
                commands += connect
                cancelled = cancelled || !connect
                true
            },
            windows = { false },
            pause = {},
        )
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            handover.start(true, true, { cancelled }) {
                error("unexpected start")
            },
        )
        assertEquals(emptyList<Boolean>(), commands)
        cancelled = false
        var attempts = 0
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            handover.start(true, true, { cancelled }) {
                attempts++
                conflict
            },
        )
        assertEquals(1, attempts)
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `cancellation after disconnect skips restore`() = runBlocking {
        val routes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet()))
        var cancelled = false
        val commands = mutableListOf<Boolean>()
        val restoreResults = mutableListOf<KaringRestoreResult>()
        val handover = KaringHandover(
            snapshot = { routes.removeFirst() },
            send = { connect ->
                commands += connect
                cancelled = cancelled || !connect
                !connect
            },
            windows = { false },
            pause = {},
        )
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            handover.start(
                consent = true,
                systemVpn = true,
                isCancelled = { cancelled },
                onRestoreResult = { restoreResults += it },
            ) {
                conflict
            },
        )
        assertEquals(listOf(KaringRestoreResult.SKIPPED), restoreResults)
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `unknown or changed owner cannot be disconnected`() = runBlocking {
        val handover = KaringHandover(
            snapshot = { setOf(DesktopVpnRouteOwner("tun1", "Other VPN")) },
            send = { error("unexpected command") },
            windows = { false },
        )
        assertEquals(conflict, handover.start(true, true) { conflict })
        val unknown = conflict.copy(conflictOwner = null)
        assertEquals(unknown, handover.start(true, true) { unknown })
    }

    @Test
    fun `Windows preflight requires an identifiable Karing tunnel`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val verified = DesktopVpnRouteOwner("Karing TUN", "Karing Tunnel")
        val routes = ArrayDeque(listOf(setOf(verified), setOf(verified), emptySet(), emptySet()))
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { routes.removeFirst() },
            send = {
                commands += it
                true
            },
            windows = { true },
            windowsOwnerVerified = { true },
            pause = {},
        )
        var starts = 0
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true) {
                starts++
                DesktopEngineStartOutcome.Started
            },
        )
        assertEquals(1, starts)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
        assertEquals(listOf(false), commands)
        val unknown = KaringHandover(
            snapshot = { setOf(DesktopVpnRouteOwner("tun0", "Wintun Tunnel")) },
            send = { error("unexpected command") },
            windows = { true },
            pause = {},
        )
        assertEquals(DesktopEngineStartOutcome.Started, unknown.start(true, true) { DesktopEngineStartOutcome.Started })
    }

    @Test
    fun `Windows rejects partial branding and unverified running owner`() = runBlocking {
        for ((route, verified) in listOf(
            DesktopVpnRouteOwner("tun0", "Karing Tunnel") to true,
            DesktopVpnRouteOwner("Karing TUN", "sing-tun") to true,
            DesktopVpnRouteOwner("Karing TUN", "Karing Tunnel") to false,
        )) {
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = { setOf(route) },
                send = { error("unexpected command") },
                windows = { true },
                windowsOwnerVerified = { verified },
            )
            assertEquals(
                DesktopEngineStartOutcome.Started,
                handover.start(true, true) { DesktopEngineStartOutcome.Started },
            )
        }
    }

    @Test
    fun `incomplete retry cleanup never reconnects Karing`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val routes = ArrayDeque(listOf(setOf(karing), emptySet(), emptySet()))
        val handover = KaringHandover(
            snapshot = { routes.removeFirst() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
        )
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
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (commands.lastOrNull() == true) setOf(karing) else routes.removeFirst() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
        )
        var attempts = 0
        handover.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Failed(true, "failed")
        }
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }

    @Test
    fun `cancel before retry never starts or reconnects`() {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(karing) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = { throw CancellationException("cancelled") },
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
        val handover = KaringHandover(
            snapshot = { if (commands.lastOrNull() == true) setOf(karing) else routes.removeFirst() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
        )
        var attempts = 0
        handover.start(true, true) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Started
        }
        assertEquals(KaringRestoreResult.SKIPPED, async { handover.finish() }.await())
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `finish never reconnects regardless of route inspection or cleanup`() = runBlocking {
        for (windows in listOf(false, true)) {
            repeat(2) {
                val route = if (windows) DesktopVpnRouteOwner("Karing TUN", "Karing Tunnel") else karing
                var finishing = false
                val commands = mutableListOf<Boolean>()
                val handover = KaringHandover(
                    linuxPreflight = { if (finishing) error("Unexpected inspection") else route },
                    snapshot = {
                        if (finishing) {
                            error("Unexpected inspection")
                        } else if (commands.isEmpty()) {
                            setOf(route)
                        } else {
                            emptySet()
                        }
                    },
                    send = {
                        commands += it
                        true
                    },
                    windows = { windows },
                    windowsOwnerVerified = { true },
                    pause = {},
                )
                assertEquals(
                    DesktopEngineStartOutcome.Started,
                    handover.start(true, true) { DesktopEngineStartOutcome.Started },
                )
                finishing = true
                assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
                assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
                assertEquals(listOf(false), commands)
            }
        }
    }

    @Test
    fun `changed owner on the same interface prevents reconnect`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        var cancelled = false
        val handover = KaringHandover(
            linuxPreflight = { if (cancelled) null else karing },
            snapshot = { if (cancelled) setOf(karing.copy(displayName = "other")) else setOf(karing) },
            send = {
                commands += it
                cancelled = true
                true
            },
            windows = { false },
            pause = {},
        )
        assertEquals(DesktopEngineStartOutcome.Cancelled, handover.start(true, true, { cancelled }) { conflict })
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `another start cannot enter while handover is owned`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { karing.takeIf { commands.isEmpty() } },
            snapshot = { if (commands.isEmpty()) setOf(karing) else emptySet() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true) { DesktopEngineStartOutcome.Started },
        )
        assertEquals(listOf(false), commands)
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            async { handover.start(true, true) { error("Unexpected startup") } }.await(),
        )
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
        assertEquals(listOf(false), commands)
    }
}
