package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverRevalidationMatrixTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing", 7)
    private val conflict = DesktopEngineStartOutcome.Failed(
        true, "conflict", "ROUTE_CONFLICT", "tun0", "karing",
    )

    @Test
    fun `Windows owner revoked between preflight and dispatch prevents disconnect`() = runBlocking {
        var verifications = 0
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(DesktopVpnRouteOwner("Karing TUN", "Karing Tunnel")) },
            send = { error("Unexpected command") },
            windows = { true },
            windowsOwnerVerified = { ++verifications == 1 },
        )

        val result = handover.start(true, true) { error("Unexpected startup") }
        assertEquals(2, verifications)
        assertEquals("Karing TUN", (result as DesktopEngineStartOutcome.Failed).conflictInterface)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `waiting callback cancellation prevents revalidation and dispatch`() = runBlocking {
        var cancelled = false
        var inspections = 0
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = {
                inspections++
                setOf(route)
            },
            send = { error("Unexpected command") },
            windows = { false },
        )

        val result = handover.start(
            true, true,
            isCancelled = { cancelled },
            onWaiting = {
                cancelled = true
                true
            },
            validateBeforeHandover = { error("Unexpected validation") },
        ) { conflict }

        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(0, inspections)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `only complete Karing route conflicts are eligible for handover`() = runBlocking {
        val failures = listOf(
            conflict.copy(cleanupComplete = false),
            conflict.copy(errorCode = "OTHER"),
            conflict.copy(conflictOwner = null),
            conflict.copy(conflictOwner = "other"),
            conflict.copy(conflictInterface = null),
        )
        for (failure in failures) {
            var waiting = false
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = { error("Unexpected route inspection") },
                send = { error("Unexpected command") },
                windows = { false },
            )
            val result = handover.start(
                true,
                true,
                onWaiting = {
                    waiting = true
                    true
                },
            ) { failure }
            assertEquals(failure, result)
            assertFalse(waiting)
        }
    }

    @Test
    fun `changed route evidence prevents dispatch even when the owner remains Karing`() = runBlocking {
        val observations = listOf(
            null,
            emptySet(),
            setOf(route.copy(interfaceName = "tun1")),
            setOf(route, route.copy(interfaceName = "tun1")),
        )
        for (observed in observations) {
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = { observed },
                send = { error("Unexpected command") },
                windows = { false },
            )
            assertEquals(conflict, handover.start(true, true) { conflict })
        }
    }

    @Test
    fun `cancelled disconnect waits for verified route removal before restoring`() = runBlocking {
        var cancelled = false
        var routePresent = true
        var restoreRequested = false
        var waits = 0
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { if (routePresent) setOf(route) else emptySet() },
            send = { connect ->
                commands += connect
                if (connect) {
                    restoreRequested = true
                    routePresent = true
                } else {
                    cancelled = true
                }
                true
            },
            windows = { false },
            pause = {},
            restorePause = {
                waits++
                routePresent = false
            },
        )

        val result = handover.start(true, true, isCancelled = { cancelled }) {
            error("Unexpected startup")
        }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(1, waits)
        assertTrue(restoreRequested)
        assertEquals(listOf(false, true), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `retry cancelled before startup restores disconnected owner`() = runBlocking {
        var routePresent = true
        var attempts = 0
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (routePresent) setOf(route) else emptySet() },
            send = { connect ->
                commands += connect
                routePresent = connect
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )

        val result = handover.start(true, true, retryCancelledWithoutStart = { true }) {
            if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Cancelled
        }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(2, attempts)
        assertEquals(listOf(false, true), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancelled or rejected retry cannot reconnect while cleanup is unknown`() = runBlocking {
        for (retry in listOf(DesktopEngineStartOutcome.Cancelled, DesktopEngineStartOutcome.Rejected)) {
            var routePresent = true
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = { if (routePresent) setOf(route) else emptySet() },
                send = { connect ->
                    commands += connect
                    routePresent = connect
                    true
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            var attempts = 0
            val result = handover.start(true, true) {
                if (attempts++ == 0) conflict else retry
            }
            assertEquals(retry, result)
            assertEquals(2, attempts)
            assertEquals(listOf(false), commands)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        }
    }

    @Test
    fun `exception during retry does not restore over potentially live resources`() = runBlocking {
        var routePresent = true
        var attempts = 0
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (routePresent) setOf(route) else emptySet() },
            send = { connect ->
                commands += connect
                routePresent = connect
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        val failure = IllegalStateException("startup failed")
        val caught = try {
            handover.start(true, true) {
                if (attempts++ == 0) conflict else throw failure
            }
            null
        } catch (exception: IllegalStateException) {
            exception
        }
        assertEquals(failure, caught)
        assertEquals(listOf(false), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }
}
