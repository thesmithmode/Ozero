package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxTelegramUnderlayRelayTest {
    @Test
    fun `WARP egress request carries exact owner mark parent and interface fields`() {
        val request = LinuxTelegramUnderlayRelay.buildStartRequest(
            ownerUid = 1000,
            mode = "tgwss-warp-egress",
            socketMark = 439,
            parentLeaseId = "12345678-1234-4234-8234-123456789abc",
            interfaceName = "ozero-warp0",
        )

        assertEquals(1, request.getInt("version"))
        assertEquals("tgwss-warp-egress", request.getString("mode"))
        assertEquals(1000, request.getInt("ownerUid"))
        assertEquals(439, request.getInt("socketMark"))
        assertEquals("12345678-1234-4234-8234-123456789abc", request.getString("parentLeaseId"))
        assertEquals("ozero-warp0", request.getString("interfaceName"))
        assertEquals(6, request.length())
    }

    @Test
    fun `WARP egress request rejects mismatched mark and malformed parent lease`() {
        assertThrows(IllegalArgumentException::class.java) {
            LinuxTelegramUnderlayRelay.buildStartRequest(
                1000,
                "tgwss-warp-egress",
                438,
                "12345678-1234-4234-8234-123456789abc",
                "ozero-warp0",
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LinuxTelegramUnderlayRelay.buildStartRequest(
                1000,
                "tgwss-warp-egress",
                439,
                "invalid",
                "ozero-warp0",
            )
        }
    }

    @Test
    fun `WARP route lease stop can be retried after broker cleanup failure`() {
        var stopCalls = 0
        val lease = LinuxHelperSessionLease(
            "12345678-1234-4234-8234-123456789abc",
            LinuxHelperReady(ready = "READY", port = 12345, token = ByteArray(32)),
            CompletableFuture(),
        ) {
            stopCalls++
            if (stopCalls == 1) throw LinuxHelperBrokerException("route cleanup failed")
        }
        val session = LinuxTelegramUnderlayRelay.Session(lease, 12345, ByteArray(32))

        assertThrows(IOException::class.java) { session.close() }
        session.close()

        assertEquals(2, stopCalls)
    }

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
