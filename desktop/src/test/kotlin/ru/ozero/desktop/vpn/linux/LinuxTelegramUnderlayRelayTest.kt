package ru.ozero.desktop.vpn.linux

import java.io.IOException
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

        val parsed = LinuxTelegramUnderlayRelay.parseReady("READY 43210 $encoded")

        assertEquals(43210, parsed.first)
        assertArrayEquals(token, parsed.second)
    }

    @Test
    fun `readiness parser rejects invalid ports and credentials`() {
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady("READY 0 ${"A".repeat(43)}")
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady("READY 65536 ${"A".repeat(43)}")
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady("READY 43210 short")
        }
    }
}
