package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxTelegramUnderlayLifecycleTest {
    private val parent = "12345678-1234-4234-8234-123456789abc"

    @Test
    fun `ready parser erases input after malformed headers lengths credentials and port digits`() {
        val token = "A".repeat(43)
        val invalid = listOf(
            "READY  $token", "READY 123456 $token", "READY 1" + "0".repeat(44),
            "READY 12x $token", "READY 1/ $token", "READY : $token", "READY 1 ${token}A",
            "READY 1 " + "x".repeat(101),
            "READY 1 " + "A".repeat(42) + "B",
            "READY 1 " + "A".repeat(42) + "=",
            "READY 1 " + "a".repeat(42) + "/",
            "READY 1 " + "a".repeat(42) + "+",
        ) + "READY ".indices.map { index -> "READY 1 $token".replaceRange(index, index + 1, "?") }

        for (frame in invalid) {
            val bytes = frame.toByteArray()
            assertThrows(IOException::class.java) { LinuxTelegramUnderlayRelay.parseReady(bytes) }
            assertArrayEquals(ByteArray(bytes.size), bytes)
        }
        val urlToken = "-_".repeat(21) + "A"
        for (port in listOf(1, 65535)) {
            val bytes = "READY $port $urlToken".toByteArray()
            val (parsedPort, decoded) = LinuxTelegramUnderlayRelay.parseReady(bytes)
            assertEquals(port, parsedPort)
            assertArrayEquals(java.util.Base64.getUrlDecoder().decode(urlToken), decoded)
            assertArrayEquals(ByteArray(bytes.size), bytes)
        }
    }

    @Test
    fun `underlay is retired and warp requires a bounded adapter name and valid parent`() {
        fun underlay(mark: Int, id: String?, name: String?) =
            LinuxTelegramUnderlayRelay.buildStartRequest(1000, "tgwss-underlay", mark, id, name)

        assertThrows(IllegalArgumentException::class.java) { underlay(438, null, null) }
        assertThrows(IllegalArgumentException::class.java) { underlay(439, null, null) }
        assertThrows(IllegalArgumentException::class.java) { underlay(438, parent, null) }
        assertThrows(IllegalArgumentException::class.java) { underlay(438, null, "ozero") }
        for ((uid, mode) in listOf(0L to "tgwss-underlay", 1000L to "other")) {
            assertThrows(IllegalArgumentException::class.java) {
                LinuxTelegramUnderlayRelay.buildStartRequest(uid, mode, 438, null, null)
            }
        }
        for ((id, name) in listOf(null to "ozero", parent to null, parent to "a/b", parent to "x".repeat(16))) {
            assertThrows(IllegalArgumentException::class.java) {
                LinuxTelegramUnderlayRelay.buildStartRequest(1000, "warp-full-egress", 439, id, name, false)
            }
        }
    }

    @Test
    fun `interrupted stop blocks further connects until retry and successful stop is idempotent`() {
        val timeouts = mutableListOf<Long>()
        val lease = LinuxHelperSessionLease(parent, LinuxHelperReady(), CompletableFuture()) { timeout ->
            timeouts += timeout
            if (timeouts.size == 1) throw LinuxHelperBrokerException("interrupted", InterruptedException())
        }
        val session = LinuxTelegramUnderlayRelay.Session(lease, 12345, ByteArray(32))
        try {
            val failure = assertThrows(IOException::class.java) { session.close() }
            assertTrue(failure.cause?.cause is InterruptedException)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        val target = InetSocketAddress("149.154.175.50", 443)
        assertThrows(IllegalStateException::class.java) { session.connectWarpTarget(target, 1000) }
        session.close()
        session.close()
        assertEquals(listOf(120_000L, 120_000L), timeouts)
    }

    @Test
    fun `local session rejects invalid ports and incomplete credentials without contacting the helper`() {
        val lease = LinuxHelperSessionLease(parent, LinuxHelperReady(), CompletableFuture()) {
            error("unexpected stop")
        }
        for ((port, size) in listOf(0 to 32, 65536 to 32, 1 to 31, 65535 to 33)) {
            assertThrows(IllegalArgumentException::class.java) {
                LinuxTelegramUnderlayRelay.Session(lease, port, ByteArray(size))
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `partial readiness stops exactly the issued lease before reporting the missing field`() {
        assumeTrue(currentLinuxUid() > 0)
        val cases = listOf(
            JSONObject().put("ready", "WAIT") to "invalid readiness status",
            JSONObject().put("ready", "READY") to "no listening port",
            JSONObject().put("ready", "READY").put("port", 12345) to "no session token",
        )
        for ((metadata, reason) in cases) {
            withBroker(metadata) {
                val failure = assertThrows(IOException::class.java) {
                    LinuxTelegramUnderlayRelay().startWarpFullEgress(parent, "ozero-warp", false)
                }
                assertTrue(failure.message.orEmpty().contains(reason), failure.message)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `WARP egress lease preserves parent identity and releases once through the broker`() {
        assumeTrue(currentLinuxUid() > 0)
        val metadata = JSONObject().put("ready", "READY").put("port", 12345).put("token", "A".repeat(43))
        val frames = withBroker(metadata) {
            val relay = LinuxTelegramUnderlayRelay()
            relay.startWarpFullEgress(parent, "ozero-warp", false).use { session ->
                assertEquals(12345, session.port)
                assertFalse(relay.cancelPendingStart())
            }
        }
        val payload = frames.first().getJSONObject("payload")
        assertEquals("warp-full-egress", payload.getString("mode"))
        assertEquals(parent, payload.getString("parentLeaseId"))
        assertEquals("ozero-warp", payload.getString("interfaceName"))
    }

    private fun withBroker(metadata: JSONObject, block: () -> Unit): List<JSONObject> {
        val process = FakeBrokerProcess(startResultOverride = metadata)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000 },
            shutdownTimeoutMillis = 1000,
            diagnosticLogger = { _, _ -> },
        )
        try {
            client.use {
                LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                    block()
                    val frames = process.requestBytes.toString(Charsets.UTF_8.name()).lineSequence()
                        .filter(String::isNotBlank).map(::JSONObject).toList()
                    assertEquals(listOf("start", "stop"), frames.map { it.getString("operation") })
                    val id = frames.first().getString("leaseId")
                    assertEquals(id, frames.last().getString("leaseId"))
                    LinuxHelperSessionBroker.stop(id)
                    assertEquals(2, process.requestCount.get())
                    return frames
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }
}
