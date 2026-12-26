package ru.ozero.desktop.vpn.core

import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverSafetyTest {
    private val karing = DesktopVpnRouteOwner("tun0", "karing", 7)
    private val other = DesktopVpnRouteOwner("tun1", "Other VPN")

    @Test
    fun `unknown local routes defer to startup while failed privileged verification still prevents it`() = runBlocking {
        for (unavailable in listOf(false, true)) {
            var verified = false
            val handover = KaringHandover(
                linuxPreflight = {
                    verified = true
                    error("Helper unavailable")
                },
                snapshot = { if (unavailable) null else setOf(karing) },
                send = { error("Unexpected command") },
                windows = { false },
            )
            val authoritative = DesktopEngineStartOutcome.Failed(true, "Authoritative helper refusal")
            val result = handover.start(true, true) {
                check(unavailable) { "Unexpected startup after failed privileged verification" }
                authoritative
            }
            if (unavailable) {
                assertEquals(authoritative, result)
            } else {
                assertEquals("ROUTING_POLICY_UNVERIFIED", (result as DesktopEngineStartOutcome.Failed).errorCode)
                assertTrue(result.cleanupComplete)
            }
            assertEquals(!unavailable, verified)
        }
    }

    @Test
    fun `preflight cancellation propagates without disconnecting a tunnel`() {
        val handover = KaringHandover(
            linuxPreflight = { throw CancellationException("Cancelled") },
            snapshot = { setOf(karing) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { handover.start(true, true) { error("Unexpected startup") } }
        }
    }

    @Test
    fun `revalidation rejects a different or unverifiable tunnel`() = runBlocking {
        for (verified in listOf(null, other)) {
            var checks = 0
            val handover = KaringHandover(
                linuxPreflight = { if (checks++ == 0) karing else verified },
                snapshot = { setOf(karing) },
                send = { error("Unexpected command") },
                windows = { false },
            )
            val result = handover.start(true, true) { error("Unexpected startup") }
            assertEquals(karing.interfaceName, (result as DesktopEngineStartOutcome.Failed).conflictInterface)
            assertEquals(2, checks)
        }
    }

    @Test
    fun `verification failure during revalidation leaves the tunnel untouched`() = runBlocking {
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (checks++ > 0) error("Helper unavailable")
                karing
            },
            snapshot = { setOf(karing) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(true, true) { error("Unexpected startup") }
        assertEquals("ROUTING_POLICY_UNVERIFIED", (result as DesktopEngineStartOutcome.Failed).errorCode)
    }

    @Test
    fun `waiting rejection and policy validation prevent disconnect`() = runBlocking {
        val handover = KaringHandover(
            linuxPreflight = { karing },
            snapshot = { setOf(karing) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            handover.start(true, true, onWaiting = { false }) { error("Unexpected startup") },
        )
        val result = handover.start(
            true, true, validateBeforeHandover = { "Policy changed" },
        ) { error("Unexpected startup") }
        assertEquals("Policy changed", (result as DesktopEngineStartOutcome.Failed).message)
        assertTrue(result.cleanupComplete)
    }

    @Test
    fun `failed disconnect does not reconnect or start`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { karing },
            snapshot = { setOf(karing) },
            send = {
                commands += it
                false
            },
            windows = { false },
        )
        val result = handover.start(true, true) { error("Unexpected startup") }
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation while waiting restores only after the disconnect clears`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val commands = Collections.synchronizedList(mutableListOf<Boolean>())
        val handover = KaringHandover(
            linuxPreflight = { karing },
            snapshot = { if (commands.lastOrNull() == false) emptySet() else setOf(karing) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {
                waiting.complete(Unit)
                awaitCancellation()
            },
            restorePause = {},
        )
        val attempt = async { handover.start(true, true) { error("Unexpected startup") } }
        withTimeout(5_000) {
            waiting.await()
            attempt.cancelAndJoin()
        }
        assertEquals(listOf(false, true), commands.toList())
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancelled retry never restores while cleanup is unknown`() {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { karing },
            snapshot = { if (commands.isEmpty()) setOf(karing) else emptySet() },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        assertThrows(CancellationException::class.java) {
            runBlocking {
                handover.start(true, true) { throw CancellationException("Startup cancelled") }
            }
        }
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `cancellation at retry boundary restores the verified competitor`() = runBlocking {
        val commands = Collections.synchronizedList(mutableListOf<Boolean>())
        var cancelled = false
        val handover = KaringHandover(
            linuxPreflight = { karing },
            snapshot = { if (commands.lastOrNull() == false) emptySet() else setOf(karing) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        val result = handover.start(
            true, true, isCancelled = { cancelled }, onStarting = { cancelled = true },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(listOf(false, true), commands.toList())
    }

    @Test
    fun `restored route must pass verification even when helper fails`() = runBlocking {
        val commands = Collections.synchronizedList(mutableListOf<Boolean>())
        val handover = KaringHandover(
            linuxPreflight = {
                if (commands.lastOrNull() == true) error("Helper unavailable")
                karing
            },
            snapshot = { if (commands.lastOrNull() == false) emptySet() else setOf(karing) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true) { DesktopEngineStartOutcome.Started },
        )
        assertEquals(KaringRestoreResult.FAILED, handover.finish(false, true))
        assertEquals(listOf(false, true), commands.toList())
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `restoration never replaces a different or unknown VPN`() = runBlocking {
        for (observed in listOf(null, setOf(other), setOf(karing, other))) {
            var finished = false
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = { karing },
                snapshot = {
                    when {
                        finished -> observed
                        commands.isEmpty() -> setOf(karing)
                        else -> emptySet()
                    }
                },
                send = {
                    commands += it
                    true
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            assertEquals(
                DesktopEngineStartOutcome.Started,
                handover.start(true, true) { DesktopEngineStartOutcome.Started },
            )
            finished = true
            val expected = if (observed == null) KaringRestoreResult.FAILED else KaringRestoreResult.SKIPPED
            assertEquals(expected, handover.finish(false, true))
            assertEquals(listOf(false), commands)
        }
    }

    @Test
    fun `unknown or changed owner during disconnect does not trigger restoration`() = runBlocking {
        for (observed in listOf(null, setOf(other), setOf(karing))) {
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = { if (commands.isEmpty()) karing else null },
                snapshot = { if (commands.isEmpty()) setOf(karing) else observed },
                send = {
                    commands += it
                    true
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            val result = handover.start(true, true) { error("Unexpected startup") }
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertEquals(listOf(false), commands)
        }
    }

    @Test
    fun `incomplete cleanup releases ownership without reconnecting`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { karing },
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
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, false))
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        assertEquals(listOf(false), commands)
    }
}
