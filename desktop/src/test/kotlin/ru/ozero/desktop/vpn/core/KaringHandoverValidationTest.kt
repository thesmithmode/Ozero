package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.DesktopVpnTakeoverDetector
import ru.ozero.desktop.desktopTakeoverBaseline

class KaringHandoverValidationTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing", 7)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed revalidation restores only if another VPN has not taken ownership`(foreignOwner: Boolean) =
        runBlocking {
            val foreign = DesktopVpnRouteOwner("tun1", "Office")
            var routes = setOf(route)
            var validations = 0
            var starts = 0
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = { route },
                snapshot = { routes },
                send = { connect ->
                    commands += connect
                    routes = if (connect) setOf(route) else emptySet()
                    true
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            val result = handover.start(
                true,
                true,
                validateBeforeHandover = {
                    if (++validations == 2) {
                        if (foreignOwner) routes = setOf(foreign)
                        "invalid setup"
                    } else {
                        null
                    }
                },
            ) {
                starts++
                DesktopEngineStartOutcome.Started
            }
            assertEquals(DesktopEngineStartOutcome.Failed(true, "invalid setup"), result)
            assertEquals(2, validations)
            assertEquals(0, starts)
            assertEquals(if (foreignOwner) listOf(false) else listOf(false, true), commands)
            assertEquals(if (foreignOwner) setOf(foreign) else setOf(route), routes)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        }

    @Test
    fun `released handover cannot adopt an early external owner as baseline`() = runBlocking<Unit> {
        var routes = setOf(route)
        var baseline = desktopTakeoverBaseline(routes)
        val incoming = DesktopVpnRouteOwner("tun1", "Other")
        val events = mutableListOf<String>()
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { routes },
            send = {
                events += "disconnect"
                routes = emptySet()
                true
            },
            windows = { false },
            pause = {},
        )
        val result = handover.start(
            true, true,
            onHandoverReleased = {
                events += "released"
                baseline = emptySet()
            },
            onStarting = { events += "starting" },
        ) {
            routes = setOf(incoming)
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, result)
        assertEquals(listOf("disconnect", "released", "starting"), events)
        val detector = DesktopVpnTakeoverDetector(baseline)
        assertEquals(null, detector.observe(routes))
        assertEquals(incoming, detector.observe(routes))
        handover.finish(true, true)
    }

    @Test
    fun `baseline retains interfaces until ownership is established`() {
        val own = DesktopVpnRouteOwner("Ozero0", "Ozero")
        assertEquals(setOf(route, own), desktopTakeoverBaseline(setOf(route, own)))
        assertEquals(emptySet<DesktopVpnRouteOwner>(), desktopTakeoverBaseline(null))
    }

    @Test
    fun `cancellation after release restores without starting the tunnel`() = runBlocking<Unit> {
        var routes = setOf(route)
        var cancelled = false
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { routes },
            send = { connect ->
                commands += connect
                routes = if (connect) setOf(route) else emptySet()
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        val result = handover.start(
            true, true,
            isCancelled = { cancelled },
            onHandoverReleased = { cancelled = true },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(listOf(false, true), commands)
        assertEquals(setOf(route), routes)
    }

    @Test
    fun `Windows owner lost during validation is never sent a disconnect`() = runBlocking<Unit> {
        var verified = true
        val windowsRoute = DesktopVpnRouteOwner("Karing", "Karing")
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(windowsRoute) },
            send = { error("Unexpected command") },
            windows = { true },
            windowsOwnerVerified = { verified },
        )
        val result = handover.start(
            true, true,
            validateBeforeHandover = {
                verified = false
                null
            },
        ) { error("Unexpected startup") }
        assertEquals("Karing", (result as DesktopEngineStartOutcome.Failed).conflictInterface)
    }

    @Test
    fun `Linux rejects invalid setup before disconnecting verified Karing`() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        val handover = KaringHandover(
            linuxPreflight = {
                events += "verify"
                route
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(
            true, true,
            validateBeforeHandover = {
                events += "validate"
                "invalid setup"
            },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Failed(true, "invalid setup"), result)
        assertEquals(listOf("verify", "validate"), events)
    }

    @Test
    fun `Windows validates verified owner before dispatching disconnect`() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(DesktopVpnRouteOwner("karing", "Karing")) },
            send = { error("Unexpected command") },
            windows = { true },
            windowsOwnerVerified = { true },
        )
        val result = handover.start(
            true, true,
            validateBeforeHandover = {
                events += "validate"
                "invalid setup"
            },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Failed(true, "invalid setup"), result)
        assertEquals(listOf("validate"), events)
    }

    @Test
    fun `owner replaced during setup validation is never disconnected`() = runBlocking<Unit> {
        var owner = route
        val handover = KaringHandover(
            linuxPreflight = { owner },
            snapshot = { setOf(owner) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(
            true, true,
            validateBeforeHandover = {
                owner = DesktopVpnRouteOwner("tun1", "Other")
                null
            },
        ) { error("Unexpected startup") }
        assertEquals("tun0", (result as DesktopEngineStartOutcome.Failed).conflictInterface)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation during setup validation prevents dispatch`() = runBlocking<Unit> {
        var cancelled = false
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(
            true, true,
            isCancelled = { cancelled },
            validateBeforeHandover = {
                cancelled = true
                null
            },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
    }

    @Test
    fun `ordinary startup and foreign conflicts do not validate or disconnect Karing`() = runBlocking<Unit> {
        val handover = KaringHandover(
            snapshot = { setOf(DesktopVpnRouteOwner("tun0", "Office")) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val conflict = DesktopEngineStartOutcome.Failed(
            true, "conflict", "ROUTE_CONFLICT", "tun0", "Office",
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true, validateBeforeHandover = { error("Unexpected validation") }) {
                DesktopEngineStartOutcome.Started
            },
        )
        assertEquals(
            conflict,
            handover.start(true, true, validateBeforeHandover = { error("Unexpected validation") }) { conflict },
        )
    }
}
