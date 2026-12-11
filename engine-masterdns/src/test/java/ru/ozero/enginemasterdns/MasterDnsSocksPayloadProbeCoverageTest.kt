package ru.ozero.enginemasterdns

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread

class MasterDnsSocksPayloadProbeCoverageTest {

    @Test
    fun `probe rejects invalid ports timeout and oversized domain before connecting`() = runTest {
        assertFailsWithIo { MasterDnsSocksPayloadProbe.probe("127.0.0.1", 0) }
        assertFailsWithIo { MasterDnsSocksPayloadProbe.probe("127.0.0.1", 1, targetPort = 0) }
        assertFailsWithIo { MasterDnsSocksPayloadProbe.probe("127.0.0.1", 1, timeoutMs = 0) }

        ScriptedSocksServer().use { server ->
            assertFailsWithIo {
                MasterDnsSocksPayloadProbe.probe(
                    "127.0.0.1",
                    server.port,
                    targetHost = "x".repeat(256),
                    timeoutMs = 1_000,
                )
            }
        }
    }

    @Test
    fun `probe rejects malformed SOCKS greeting and connect response versions`() = runTest {
        ScriptedSocksServer(greeting = byteArrayOf(0x04, 0x00)).use { server ->
            assertFailsWithIo { server.probe() }
        }
        ScriptedSocksServer(greeting = byteArrayOf(0x05, 0x02)).use { server ->
            assertFailsWithIo { server.probe() }
        }
        ScriptedSocksServer(connectReply = socksConnectReply(version = 0x04)).use { server ->
            assertFailsWithIo { server.probe() }
        }
    }

    @Test
    fun `probe accepts domain and IPv6 bound addresses and rejects unsupported address type`() = runTest {
        val domainReply = socksConnectReply(atyp = 0x03, body = byteArrayOf(3, 0x61, 0x62, 0x63, 0, 80))
        ScriptedSocksServer(connectReply = domainReply).use { assertTrue(it.probe() >= 0) }
        ScriptedSocksServer(connectReply = socksConnectReply(atyp = 0x04, body = ByteArray(18)))
            .use { assertTrue(it.probe() >= 0) }
        ScriptedSocksServer(connectReply = socksConnectReply(atyp = 0x02, body = byteArrayOf(0, 80)))
            .use { assertFailsWithIo { it.probe() } }
    }

    @Test
    fun `probe rejects missing and truncated bound-address data`() = runTest {
        ScriptedSocksServer(connectReply = byteArrayOf(0x05, 0x00, 0x00, 0x03))
            .use { assertFailsWithIo { it.probe() } }
        ScriptedSocksServer(connectReply = socksConnectReply(atyp = 0x01, body = byteArrayOf(127, 0, 0, 1, 0)))
            .use { assertFailsWithIo { it.probe() } }
    }

    private suspend fun ScriptedSocksServer.probe(): Long =
        MasterDnsSocksPayloadProbe.probe("127.0.0.1", port, timeoutMs = 1_000)

    private suspend fun assertFailsWithIo(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue(
            error is IllegalArgumentException || error is IOException,
            "Expected validation or protocol IOException, got $error",
        )
    }

    private class ScriptedSocksServer(
        greeting: ByteArray = byteArrayOf(0x05, 0x00),
        private val connectReply: ByteArray = socksConnectReply(),
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int = server.localPort
        private val worker = thread(start = true) {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    input.readFully(ByteArray(3))
                    output.write(greeting)
                    output.flush()
                    if (greeting.contentEquals(byteArrayOf(0x05, 0x00))) {
                        val requestHeader = ByteArray(5)
                        input.readFully(requestHeader)
                        val hostLength = requestHeader[4].toInt() and 0xFF
                        input.readFully(ByteArray(hostLength + 2))
                        output.write(connectReply)
                        output.flush()
                    }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            worker.join(1_000)
        }
    }
}

private fun socksConnectReply(
    version: Int = 0x05,
    reply: Int = 0x00,
    atyp: Int = 0x01,
    body: ByteArray = byteArrayOf(127, 0, 0, 1, 0, 80),
): ByteArray = byteArrayOf(version.toByte(), reply.toByte(), 0x00, atyp.toByte()) + body

private fun java.io.InputStream.readFully(buffer: ByteArray) {
    var offset = 0
    while (offset < buffer.size) {
        val read = read(buffer, offset, buffer.size - offset)
        if (read < 0) throw IOException("eof")
        offset += read
    }
}
