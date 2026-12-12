package ru.ozero.enginewarp

import android.net.LocalSocket
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkConstructor
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WarpUapiTransportTest {
    @TempDir lateinit var root: File

    private fun withSocket(reply: String, test: (ByteArrayOutputStream) -> Unit) {
        root.resolve("sockets").mkdir()
        root.resolve("sockets/test.sock").createNewFile()
        val request = ByteArrayOutputStream()
        mockkConstructor(LocalSocket::class) {
            justRun { anyConstructed<LocalSocket>().connect(any()) }
            justRun { anyConstructed<LocalSocket>().soTimeout = any() }
            every { anyConstructed<LocalSocket>().outputStream } returns request
            every { anyConstructed<LocalSocket>().inputStream } answers { reply.byteInputStream() }
            justRun { anyConstructed<LocalSocket>().close() }
            test(request)
        }
    }

    @Test
    fun bothQueriesUseBoundedReadsAndStopAtFirstReplyBoundary() {
        val reply = "public_key=one\nrx_bytes=2\nlast_handshake_time_sec=0\n" +
            "public_key=two\ntx_bytes=7\nrx_bytes=3\nlast_handshake_time_sec=invalid\n\n" +
            "last_handshake_time_sec=1\ntx_bytes=999\n"
        withSocket(reply) { request ->
            assertEquals(WarpUapiState(null, 5L, 7L, 2), WarpUapi.readState(root.path, "test"))
            assertFalse(WarpHandshakeUapi.check(root.path, "test"))
            assertEquals("get=1\n\nget=1\n\n", request.toString("UTF-8"))
            verifyOrder {
                anyConstructed<LocalSocket>().connect(any())
                anyConstructed<LocalSocket>().soTimeout = 100
                anyConstructed<LocalSocket>().close()
                anyConstructed<LocalSocket>().connect(any())
                anyConstructed<LocalSocket>().soTimeout = 50
                anyConstructed<LocalSocket>().close()
            }
        }
    }

    @Test
    fun futureHandshakeIsClampedAndCloseFailureDoesNotDiscardSuccessfulReply() {
        withSocket("last_handshake_time_sec=-1\nlast_handshake_time_sec= ${Long.MAX_VALUE} \n") {
            every { anyConstructed<LocalSocket>().close() } throws IOException("already closed")
            assertEquals(WarpUapiState(0L, 0L, 0L, 0), WarpUapi.readState(root.path, "test"))
            assertTrue(WarpHandshakeUapi.check(root.path, "test"))
            verify(exactly = 2) { anyConstructed<LocalSocket>().close() }
        }
    }

    @Test
    fun refusedConnectionClosesBothSocketsWithoutWriting() {
        withSocket("") { request ->
            every { anyConstructed<LocalSocket>().connect(any()) } throws IOException("stale socket")
            assertNull(WarpUapi.readState(root.path, "test"))
            assertFalse(WarpHandshakeUapi.check(root.path, "test"))
            assertEquals(0, request.size())
            verify(exactly = 2) { anyConstructed<LocalSocket>().close() }
        }
    }

    @Test
    fun failedReadClosesBothSocketsAndNeverReportsAHandshake() {
        withSocket("") { request ->
            every { anyConstructed<LocalSocket>().inputStream } throws IOException("socket closed")
            assertNull(WarpUapi.readState(root.path, "test"))
            assertFalse(WarpHandshakeUapi.check(root.path, "test"))
            assertEquals("get=1\n\nget=1\n\n", request.toString("UTF-8"))
            verify(exactly = 2) { anyConstructed<LocalSocket>().close() }
        }
    }

    @Test
    fun missingRootReportsAbsentSocketDirectories() {
        val missing = root.resolve("missing").path
        assertEquals(
            "[$missing]={null}; [sockets/]={absent}; [wireguard/]={absent}",
            WarpSocketDiagnostics.listSocketCandidates(missing),
        )
    }

    @Test
    fun diagnosticsDistinguishAbsentHandshakeFromFreshHandshake() {
        val state = WarpUapiState(null, 10, 20, 2)
        assertEquals("peers=2 rx=10 tx=20 hsAge=never", state.toDiagString())
        assertEquals("peers=2 rx=10 tx=20 hsAge=0", state.copy(handshakeAgeSeconds = 0).toDiagString())
    }

    @Test
    fun fileCollisionsAreDistinguishedFromMissingSocketDirectories() {
        assertTrue(root.resolve("sockets").createNewFile())
        assertTrue(root.resolve("wireguard").createNewFile())
        val diagnostic = WarpSocketDiagnostics.listSocketCandidates(root.path)
        assertTrue(diagnostic.endsWith("; [sockets/]={empty}; [wireguard/]={empty}"))
        assertEquals(
            setOf("sockets", "wireguard"),
            diagnostic.substringAfter("={").substringBefore('}').split(',').toSet(),
        )
    }

    @Test
    fun lineDecoderSkipsMissingKeysButKeepsNonnumericPeerRecordsAndCounterLimits() {
        val decode = WarpUapi::class.java.getDeclaredMethod("applyLine", String::class.java, Function2::class.java)
        decode.isAccessible = true
        val entries = mutableListOf<Pair<String, Long>>()
        val collect: (String, Long) -> Unit = { key, value -> entries.add(key to value) }
        listOf("=4", "missing", "public_key=abc=", "tx_bytes= 9223372036854775807 ", "rx_bytes=9223372036854775808")
            .forEach { decode.invoke(WarpUapi, it, collect) }
        assertEquals(listOf("public_key" to 0L, "tx_bytes" to Long.MAX_VALUE, "rx_bytes" to 0L), entries)
    }
}
