package ru.ozero.desktop.engines.fptn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class FptnUnexpectedExitCleanupTest {
    @Test
    fun `runner exit is reported after all owned resources close`() {
        var cleanupCalls = 0

        val result = cleanupFptnRunnerAfterUnexpectedExit(reason = "runner exited with code 17") {
            cleanupCalls++
        }

        assertEquals(1, cleanupCalls)
        assertTrue(result.cleanupComplete)
        assertEquals("runner exited with code 17", result.reason)
    }

    @Test
    fun `failed lease cleanup remains distinguishable from a cleaned runner exit`() {
        val result = cleanupFptnRunnerAfterUnexpectedExit(reason = "TUN interface disappeared") {
            throw IllegalStateException("route lease close failed")
        }

        assertFalse(result.cleanupComplete)
        assertEquals("TUN interface disappeared", result.reason)
    }

    @Test
    fun `TUN loss only triggers cleanup for an active Linux FPTN session`() {
        assertTrue(
            isFptnTunLost(
                isLinux = true,
                currentSession = true,
                sessionActive = true,
                interfaceExists = false,
            ),
        )
        assertFalse(
            isFptnTunLost(
                isLinux = false,
                currentSession = true,
                sessionActive = true,
                interfaceExists = false,
            ),
        )
        assertFalse(
            isFptnTunLost(
                isLinux = true,
                currentSession = false,
                sessionActive = true,
                interfaceExists = false,
            ),
        )
        assertFalse(
            isFptnTunLost(
                isLinux = true,
                currentSession = true,
                sessionActive = false,
                interfaceExists = false,
            ),
        )
    }

    @Test
    fun `invalid SNI returns a cleaned startup outcome without entering STARTING`() {
        val connection = FptnDesktopConnection()
        val token = FptnDesktopToken(
            version = 1,
            username = "user",
            password = "password",
            servers = emptyList(),
        )
        val server = FptnDesktopServer("test", "127.0.0.1", 443, "fingerprint", null)

        val result = connection.connectAsync(token, server, "invalid!sni")
            .get(1, TimeUnit.SECONDS)

        assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
        assertEquals(ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED, connection.snapshot().state)
        assertTrue(connection.stopAndClose())
    }
}
