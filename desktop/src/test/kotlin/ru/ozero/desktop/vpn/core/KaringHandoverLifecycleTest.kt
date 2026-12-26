package ru.ozero.desktop.vpn.core

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverLifecycleTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing")
    private val conflict = DesktopEngineStartOutcome.Failed(
        true, "conflict", "ROUTE_CONFLICT", "tun0", "karing",
    )

    @Test
    fun `unavailable Linux verification fails closed without exposing the exception`() = runBlocking {
        val handover = KaringHandover(
            linuxPreflight = { throw IOException("private helper details") },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(true, true) { error("Unexpected start") }
        assertEquals(
            DesktopEngineStartOutcome.Failed(
                true, "Не удалось проверить маршруты VPN.", "ROUTING_POLICY_UNVERIFIED",
            ),
            result,
        )
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation in starting callback prevents startup and disconnect`() = runBlocking {
        var cancelled = false
        val handover = KaringHandover(
            snapshot = { emptySet() },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(
            true, true,
            isCancelled = { cancelled },
            onStarting = { cancelled = true },
        ) { error("Unexpected start") }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation after disconnect confirmation requests Karing reconnect without retry`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        var disconnected = false
        var cancelled = false
        var starts = 0
        val restoration = mutableListOf<KaringRestoreResult>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (disconnected) emptySet() else setOf(route) },
            send = {
                commands += it
                disconnected = !it
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        val result = handover.start(
            true, true,
            isCancelled = { cancelled },
            onStarting = { if (starts == 1) cancelled = true },
            onRestoreResult = { restoration.add(it) },
        ) {
            starts++
            conflict
        }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(1, starts)
        assertEquals(listOf(false, true), commands)
        assertEquals(listOf(KaringRestoreResult.RESTORED), restoration)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `unknown route state after a failed retry never reconnects Karing`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        var disconnected = false
        var retryFailed = false
        var restoreFailures = 0
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = {
                when {
                    retryFailed -> null
                    disconnected -> emptySet()
                    else -> setOf(route)
                }
            },
            send = {
                commands += it
                disconnected = !it
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        var starts = 0
        val failure = DesktopEngineStartOutcome.Failed(true, "retry failed")
        assertEquals(
            failure,
            handover.start(true, true, onRestoreFailed = { restoreFailures++ }) {
                if (starts++ == 0) {
                    conflict
                } else {
                    retryFailed = true
                    failure
                }
            },
        )
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        assertEquals(listOf(false), commands)
        assertEquals(1, restoreFailures)
        assertTrue(retryFailed)
    }

    @Test
    fun `concurrent handover cannot take an existing lease`() = runBlocking {
        val activeRoute = AtomicBoolean(true)
        val acquired = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (activeRoute.get()) setOf(route) else emptySet() },
            send = { connect ->
                commands += connect
                activeRoute.set(connect)
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        val first = async {
            var starts = 0
            val result = handover.start(true, true) {
                if (starts++ == 0) conflict else DesktopEngineStartOutcome.Started
            }
            assertEquals(DesktopEngineStartOutcome.Started, result)
            acquired.complete(Unit)
            release.await()
            handover.finish(false, true)
        }
        acquired.await()
        try {
            activeRoute.set(true)
            val second = handover.start(true, true) { conflict }
            assertEquals(DesktopEngineStartOutcome.Rejected, second)
            assertFalse(first.isCompleted)
            assertEquals(listOf(false), commands)
            activeRoute.set(false)
        } finally {
            release.complete(Unit)
        }
        first.await()
        assertTrue(activeRoute.get())
        assertEquals(listOf(false, true), commands)
    }
}
