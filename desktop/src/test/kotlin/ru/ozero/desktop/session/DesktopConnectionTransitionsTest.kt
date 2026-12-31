package ru.ozero.desktop.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopConnectionTransitionsTest {
    private val idle = idleSnapshots()

    @Test
    fun `unchanged engines produce no log noise`() {
        assertEquals(DesktopConnectionTransition(emptyList()), desktopConnectionTransition(idle, idle.copy()))
    }

    @Test
    fun `every engine state change is logged once with its component`() {
        val next = idle.copy(
            singbox = idle.singbox.copy(state = DesktopVpnController.State.STARTING),
            warp = idle.warp.copy(state = DesktopWarpConnection.State.FAILED, errorMessage = "handshake"),
            fptn = idle.fptn.copy(state = DesktopVpnController.State.STARTING, operationPending = true),
            urNetwork = idle.urNetwork.copy(state = UrnetworkDesktopConnection.State.FAILED, failure = "quota"),
            proxy = idle.proxy.copy(state = DesktopVpnController.State.VERIFIED, engineId = "warp"),
            byeDpiState = DesktopVpnController.State.FAILED,
        )
        val events = desktopConnectionTransition(idle, next).events
        assertEquals(
            listOf(
                DesktopConnectionLogEvent(DesktopLogStore.Level.INFO, "sing-box", "STARTING"),
                DesktopConnectionLogEvent(DesktopLogStore.Level.ERROR, "WARP", "handshake"),
                DesktopConnectionLogEvent(
                    DesktopLogStore.Level.INFO,
                    "FPTN",
                    "STOPPED -> STARTING; operation pending",
                ),
                DesktopConnectionLogEvent(
                    DesktopLogStore.Level.ERROR,
                    "URnetwork",
                    "STOPPED -> FAILED; URnetwork connection failed",
                ),
                DesktopConnectionLogEvent(DesktopLogStore.Level.INFO, "warp", "VERIFIED"),
                DesktopConnectionLogEvent(DesktopLogStore.Level.ERROR, "ByeDPI", "FAILED"),
            ),
            events,
        )
    }

    @Test
    fun `diagnostic failures keep their stack trace and surface a profile error`() {
        val crash = IllegalStateException("tun")
        val singbox = desktopConnectionTransition(
            idle,
            idle.copy(
                singbox = idle.singbox.copy(state = DesktopVpnController.State.FAILED, diagnosticFailure = crash),
            ),
        )
        assertSame(crash, singbox.events.single().failure)
        assertEquals("sing-box connection failed", singbox.events.single().message)
        assertEquals("Proxy-движок завершился с ошибкой. Проверьте журнал.", singbox.profileError)
        val proxy = desktopConnectionTransition(
            idle,
            idle.copy(proxy = idle.proxy.copy(state = DesktopVpnController.State.FAILED, errorMessage = "route busy")),
        )
        assertEquals("route busy", proxy.profileError)
        assertEquals("Proxy engine", proxy.events.single().component)
        val rolledBack = desktopConnectionTransition(
            idle,
            idle.copy(proxy = idle.proxy.copy(diagnosticEngineId = "masque", diagnosticFailure = crash)),
        )
        assertEquals("masque", rolledBack.events.single().component)
        assertSame(crash, rolledBack.events.single().failure)
        val fptn = desktopConnectionTransition(idle, idle.copy(fptn = idle.fptn.copy(diagnosticFailure = crash)))
        assertEquals(
            DesktopConnectionLogEvent(DesktopLogStore.Level.ERROR, "FPTN", "FPTN connection failed", crash),
            fptn.events.single(),
        )
        assertNull(fptn.profileError)
    }

    @Test
    fun `successful cleanup retry does not report the retained diagnostic as a new failure`() {
        val cause = IllegalStateException("cleanup")
        val failed = idle.copy(
            proxy = idle.proxy.copy(
                engineId = "masque",
                state = DesktopVpnController.State.FAILED,
                errorMessage = "cleanup failed",
                diagnosticFailure = cause,
            ),
        )
        val stopping = failed.copy(
            proxy = failed.proxy.copy(state = DesktopVpnController.State.STOPPING, errorMessage = null),
        )
        val stopped = idle.copy(proxy = idle.proxy.copy(diagnosticFailure = cause))
        val retry = desktopConnectionTransition(failed, stopping)
        val done = desktopConnectionTransition(stopping, stopped)

        assertEquals(DesktopConnectionLogEvent(DesktopLogStore.Level.INFO, "masque", "STOPPING"), retry.events.single())
        assertEquals(DesktopConnectionLogEvent(DesktopLogStore.Level.INFO, "masque", "STOPPED"), done.events.single())
        assertNull(retry.profileError)
        assertNull(done.profileError)
        assertSame(cause, stopped.proxy.diagnosticFailure)
    }

    @Test
    fun `a failure replacing the same instance is still detected by identity`() {
        val first = idle.copy(byeDpiDiagnosticFailure = IllegalStateException("x"))
        val second = first.copy(byeDpiDiagnosticFailure = IllegalStateException("x"))
        val event = desktopConnectionTransition(first, second).events.single()
        assertEquals("Startup failed", event.message)
        assertTrue(desktopConnectionTransition(second, second).events.isEmpty())
    }
}
