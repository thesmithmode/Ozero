package ru.ozero.desktop.settings

import java.io.EOFException
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class DesktopConnectionDiagnosticsFailureTest {
    @Test
    fun `wrapped Polkit denial preserves actionable explanation without exposing causes`() {
        val failure = RouteConfigurationException(
            "Не удалось выполнить операцию VPN",
            LinuxHelperBrokerException(
                "private token=secret",
                EOFException("private endpoint"),
                errorCode = "POLKIT_FAILED",
            ),
        )

        val message = DesktopConnectionDiagnostics.sanitizeFailure(failure, "fallback")

        assertTrue(message.contains("Polkit"))
        assertTrue(message.contains("pkexec"))
        assertFalse(message.contains("secret"))
        assertFalse(message.contains("private endpoint"))
    }

    @Test
    fun `Polkit cancellation and coroutine cancellation remain recognizable`() {
        val polkit = RouteConfigurationException(
            "wrapper",
            LinuxHelperBrokerException("failure", errorCode = "POLKIT_CANCELLED"),
        )
        val cancelled = IllegalStateException("wrapper", CancellationException("private"))

        assertTrue(DesktopConnectionDiagnostics.sanitizeFailure(polkit, "fallback").contains("Polkit отменён"))
        assertEquals("Подключение отменено.", DesktopConnectionDiagnostics.sanitizeFailure(cancelled, "fallback"))
    }

    @Test
    fun `route conflict retains Karing identity without exposing exception details`() {
        val failure = RouteConfigurationException(
            "wrapper",
            LinuxHelperBrokerException(
                "token=secret",
                errorCode = "ROUTE_CONFLICT",
                conflictInterface = "tun0",
                conflictOwner = "karingservice",
            ),
        )

        val message = DesktopConnectionDiagnostics.sanitizeFailure(failure, "fallback")

        assertTrue(message.contains("Karing"))
        assertTrue(message.contains("tun0"))
        assertTrue(message.contains("Отключите VPN в Karing"))
        assertFalse(message.contains("secret"))
    }
}
