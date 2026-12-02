package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxTelegramUnderlayRelayTest {
    @Test
    fun `readiness parser accepts only valid loopback relay metadata`() {
        val token = ByteArray(32) { it.toByte() }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(token)
        val line = "READY 43210 $encoded".toByteArray(StandardCharsets.US_ASCII)

        val parsed = LinuxTelegramUnderlayRelay.parseReady(line)

        assertEquals(43210, parsed.first)
        assertArrayEquals(token, parsed.second)
        assertArrayEquals(ByteArray(line.size), line)
        parsed.second.fill(0)
        assertArrayEquals(ByteArray(token.size), parsed.second)
    }

    @Test
    fun `readiness parser rejects invalid ports and credentials`() {
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady("READY 0 ${"A".repeat(43)}".toByteArray(StandardCharsets.US_ASCII))
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady(
                "READY 65536 ${"A".repeat(43)}".toByteArray(StandardCharsets.US_ASCII),
            )
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady("READY 43210 short".toByteArray(StandardCharsets.US_ASCII))
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady(
                "READY 43210 ${"!".repeat(43)}".toByteArray(StandardCharsets.US_ASCII),
            )
        }
    }
}
