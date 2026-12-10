package ru.ozero.desktop.engines.fptn

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnDesktopConnectionSafeFailureTest {
    @Test
    fun `unknown resolver failure produces generic user guidance and retains diagnostics`() {
        val secretFailure = IllegalStateException("resolver internal token=secret-value")
        val connection = FptnDesktopConnection(resolveServerIpv4 = { throw secretFailure })

        try {
            val result = connection.connectAsync(
                FptnDesktopToken(1, "user", "password", emptyList()),
                FptnDesktopServer("test", "server.example", 443, "fingerprint", null),
                "server.example",
            ).get(2, TimeUnit.SECONDS)

            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertEquals(
                "Не удалось подключить FPTN. Проверьте настройки и повторите попытку.",
                connection.snapshot().errorMessage,
            )
            assertSame(secretFailure, connection.snapshot().diagnosticFailure)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }
}
