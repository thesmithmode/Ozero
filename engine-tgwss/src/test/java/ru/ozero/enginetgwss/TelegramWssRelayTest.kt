package ru.ozero.enginetgwss

import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TelegramWssRelayTest {
    @Test
    fun `relay transfers encrypted packets without changing boundaries and receives binary replies`() {
        val webSockets = FakeTelegramWebSockets()
        TelegramWssProxy(webSockets) {}.use { proxy ->
            Socket("127.0.0.1", proxy.start()).use { socket ->
                socket.soTimeout = 2000
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                output.write(socksRequest(41))
                output.flush()
                assertContentEquals(
                    byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0),
                    ByteArray(12).also { input.readFully(it) },
                )
                val (header, packet) = initAndPacket()
                output.write(header)
                output.write(packet, 0, 2)
                output.flush()
                output.write(packet, 2, packet.size - 2)
                output.flush()

                val session = assertNotNull(webSockets.sessions.poll(2, TimeUnit.SECONDS))
                assertEquals("kws2.web.telegram.org", session.request().url.host)
                assertEquals("https", session.request().url.scheme)
                assertContentEquals(header, assertNotNull(session.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                assertContentEquals(packet, assertNotNull(session.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                val response = byteArrayOf(9, 8, 7)
                session.listener.onMessage(session, response.toByteString())
                assertContentEquals(response, ByteArray(3).also { input.readFully(it) })
                assertEquals(3L, proxy.bytesIn)
                assertTrue(proxy.activeConnections > 0)
                session.listener.onMessage(session, "invalid text")
                assertEquals(-1, input.read())
                assertTrue(session.cancelled.get())
            }
        }
    }

    @Test
    fun `remote probe requires negotiated binary protocol and stops on close`() {
        val webSockets = FakeTelegramWebSockets()
        TelegramWssProxy(webSockets) {}.use { proxy ->
            assertNotNull(proxy.probeRemote(100))
            assertTrue(assertNotNull(webSockets.sessions.poll()).cancelled.get())
            proxy.close()
            assertNull(proxy.probeRemote(100))
        }
        TelegramWssProxy(FakeTelegramWebSockets(protocol = null)) {}.use {
            assertNull(it.probeRemote(10))
        }
        TelegramWssProxy(FakeTelegramWebSockets(connectFails = true)) {}.use {
            assertNull(it.probeRemote(10))
        }
    }

    @Test
    fun `media endpoint falls back only before init is sent`() {
        val webSockets = FakeTelegramWebSockets(rejectedHosts = setOf("kws2-1.web.telegram.org"))
        TelegramWssProxy(webSockets) {}.use { proxy ->
            Socket("127.0.0.1", proxy.start()).use { socket ->
                socket.soTimeout = 2000
                val input = DataInputStream(socket.getInputStream())
                socket.getOutputStream().apply {
                    write(socksRequest(151))
                    flush()
                }
                input.readFully(ByteArray(12))
                val (header, packet) = initAndPacket(-2)
                socket.getOutputStream().apply {
                    write(header)
                    write(packet)
                    flush()
                }
                val first = assertNotNull(webSockets.sessions.poll(2, TimeUnit.SECONDS))
                val second = assertNotNull(webSockets.sessions.poll(2, TimeUnit.SECONDS))
                assertEquals("kws2-1.web.telegram.org", first.request().url.host)
                assertEquals("kws2.web.telegram.org", second.request().url.host)
                assertTrue(first.sent.isEmpty())
                assertContentEquals(header, assertNotNull(second.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                assertContentEquals(packet, assertNotNull(second.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                second.listener.onFailure(second, java.io.IOException("closed"), null)
                assertEquals(-1, input.read())
                assertNull(webSockets.sessions.poll(100, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test
    fun `blocked direct handshake cannot delay WARP or duplicate MTProto init`() {
        val direct = FakeTelegramWebSockets(deferOpen = true)
        val fallback = FakeTelegramWebSockets()
        TelegramWssProxy(direct, fallbackWebSockets = fallback) {}.use { proxy ->
            Socket("127.0.0.1", proxy.start()).use { socket ->
                socket.soTimeout = 2000
                val input = DataInputStream(socket.getInputStream())
                socket.getOutputStream().apply {
                    write(socksRequest(41))
                    flush()
                }
                input.readFully(ByteArray(12))
                val (header, packet) = initAndPacket()
                socket.getOutputStream().apply {
                    write(header)
                    write(packet)
                    flush()
                }

                val slow = assertNotNull(direct.sessions.poll(2, TimeUnit.SECONDS))
                val winner = assertNotNull(fallback.sessions.poll(2, TimeUnit.SECONDS))
                assertContentEquals(header, assertNotNull(winner.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                assertContentEquals(packet, assertNotNull(winner.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                slow.open()
                assertTrue(slow.cancelled.get())
                assertTrue(slow.sent.isEmpty())
                slow.listener.onFailure(slow, java.io.IOException("late failure"), null)
                winner.listener.onMessage(winner, byteArrayOf(42).toByteString())
                assertEquals(42, input.read())
            }
        }
    }

    @Test
    fun `documented TLS endpoint works when Web K host is unavailable`() {
        val webSockets = FakeTelegramWebSockets(rejectedHosts = setOf("kws2.web.telegram.org"))
        TelegramWssProxy(webSockets) {}.use { proxy ->
            assertNotNull(proxy.probeRemote(100))
            assertEquals("kws2.web.telegram.org", assertNotNull(webSockets.sessions.poll()).request().url.host)
            assertEquals("venus.web.telegram.org", assertNotNull(webSockets.sessions.poll()).request().url.host)
            Socket("127.0.0.1", proxy.start()).use { socket ->
                socket.soTimeout = 2000
                val input = DataInputStream(socket.getInputStream())
                socket.getOutputStream().apply {
                    write(socksRequest(41))
                    flush()
                }
                input.readFully(ByteArray(12))
                val (header, packet) = initAndPacket()
                socket.getOutputStream().apply {
                    write(header)
                    write(packet)
                    flush()
                }
                val rejected = assertNotNull(webSockets.sessions.poll(2, TimeUnit.SECONDS))
                val accepted = assertNotNull(webSockets.sessions.poll(2, TimeUnit.SECONDS))
                assertEquals("kws2.web.telegram.org", rejected.request().url.host)
                assertEquals("venus.web.telegram.org", accepted.request().url.host)
                assertTrue(rejected.sent.isEmpty())
                assertContentEquals(header, assertNotNull(accepted.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                assertContentEquals(packet, assertNotNull(accepted.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
            }
        }
    }

    @Test
    fun `truncated and inconsistent handshakes close without creating remote sessions`() {
        val (header, _) = initAndPacket()
        val inconsistent = header.copyOf().apply { this[59] = (this[59].toInt() xor 1).toByte() }
        for (invalid in listOf(header.copyOf(63), inconsistent)) {
            val endpoints = FakeTelegramWebSockets()
            TelegramWssProxy(endpoints) {}.use { proxy ->
                withClient(proxy, invalid) { input ->
                    assertEquals(-1, input.read())
                    assertTrue(endpoints.sessions.isEmpty())
                    assertEquals(0L, proxy.bytesOut)
                }
            }
        }
    }

    @Test
    fun `failed protocol and refused init exhaust all candidates without counting bytes`() {
        for (endpoints in listOf(FakeTelegramWebSockets(protocol = null), FakeTelegramWebSockets(sendLimit = 0))) {
            TelegramWssProxy(endpoints) {}.use { proxy ->
                withClient(proxy, initAndPacket().first) { input ->
                    assertEquals(-1, input.read())
                    assertEquals(TelegramDestination(2, false).hosts, endpoints.sessions.map { it.request().url.host })
                    assertTrue(endpoints.sessions.all { it.sent.isEmpty() && it.cancelled.get() })
                    assertEquals(0L, proxy.bytesOut)
                }
            }
        }
    }

    @Test
    fun `queue overflow and refusal after init close the stream without replaying on another host`() {
        val (header, packet) = initAndPacket()
        val limit = 8_388_608L - packet.size
        for (endpoints in listOf(
            FakeTelegramWebSockets(queuedBytes = limit + 1),
            FakeTelegramWebSockets(sendLimit = 1),
            FakeTelegramWebSockets(queuedBytes = limit),
        )) {
            TelegramWssProxy(endpoints) {}.use { proxy ->
                withClient(proxy, header + packet) { input ->
                    assertEquals(-1, input.read())
                    val session = endpoints.sessions.single()
                    assertTrue(session.cancelled.get())
                    val accepted = session.queueSize() == limit
                    val expected = buildList {
                        add(header.toByteString())
                        if (accepted) add(packet.toByteString())
                    }
                    assertEquals(expected, session.sent.toList())
                    assertEquals(expected.sumOf { it.size.toLong() }, proxy.bytesOut)
                }
            }
        }
    }

    @Test
    fun `early binary messages and repeated callbacks cannot displace the winning session`() {
        val endpoints = FakeTelegramWebSockets(deferOpen = true)
        val (header, _) = initAndPacket()
        TelegramWssProxy(endpoints) {}.use { proxy ->
            Socket("127.0.0.1", proxy.start()).use { client ->
                client.soTimeout = 3000
                val input = DataInputStream(client.getInputStream())
                client.getOutputStream().write(socksRequest(41) + header)
                input.readFully(ByteArray(12))
                val first = assertNotNull(endpoints.sessions.poll(3, TimeUnit.SECONDS))
                val second = assertNotNull(endpoints.sessions.poll(3, TimeUnit.SECONDS))
                val last = assertNotNull(endpoints.sessions.poll(3, TimeUnit.SECONDS))
                first.listener.onMessage(first, byteArrayOf(99).toByteString())
                first.open()
                assertTrue(first.cancelled.get())
                assertTrue(first.sent.isEmpty())
                second.open()
                assertEquals(header.toByteString(), second.sent.single())
                last.open()
                assertTrue(last.cancelled.get())
                assertTrue(last.sent.isEmpty())
                second.listener.onMessage(second, byteArrayOf(42).toByteString())
                assertEquals(42, input.read())
                second.listener.onClosing(second, 1000, "done")
                second.listener.onClosed(second, 1000, "done")
                second.listener.onMessage(second, byteArrayOf(7).toByteString())
                assertEquals(-1, input.read())
                assertEquals(1L, proxy.bytesIn)
                assertTrue(second.cancelled.get())
            }
        }
    }

    @Test
    fun `closing the proxy during a relay upgrade prevents init and further endpoint attempts`() {
        val endpoints = FakeTelegramWebSockets(deferOpen = true)
        val completed = CountDownLatch(1)
        lateinit var proxy: TelegramWssProxy
        val factory = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                val session = endpoints.newWebSocket(request, listener)
                proxy.close()
                endpoints.sessions.single().open()
                completed.countDown()
                return session
            }
        }
        proxy = TelegramWssProxy(factory) {}
        proxy.use {
            withClient(it, initAndPacket().first) { input ->
                assertTrue(completed.await(3, TimeUnit.SECONDS))
                assertEquals(-1, input.read())
                val session = endpoints.sessions.single()
                assertTrue(session.cancelled.get())
                assertTrue(session.sent.isEmpty())
                assertEquals(0L, proxy.bytesOut)
            }
        }
    }

    @Test
    fun `simultaneous opens commit the init only to the first successful transport`() {
        val direct = FakeTelegramWebSockets(deferOpen = true)
        val fallback = FakeTelegramWebSockets()
        val competing = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                val winner = fallback.newWebSocket(request, listener)
                direct.sessions.single().open()
                return winner
            }
        }
        val (header, packet) = initAndPacket()
        TelegramWssProxy(direct, fallbackWebSockets = competing) {}.use { proxy ->
            withClient(proxy, header + packet) { input ->
                assertEquals(-1, input.read())
                assertTrue(direct.sessions.single().cancelled.get())
                assertTrue(direct.sessions.single().sent.isEmpty())
                val expected = listOf(header.toByteString(), packet.toByteString())
                assertEquals(expected, fallback.sessions.single().sent.toList())
            }
        }
    }

    private fun withClient(proxy: TelegramWssProxy, payload: ByteArray, check: (DataInputStream) -> Unit) {
        Socket("127.0.0.1", proxy.start()).use { client ->
            client.soTimeout = 3000
            val input = DataInputStream(client.getInputStream())
            client.getOutputStream().write(socksRequest(41) + payload)
            client.shutdownOutput()
            input.readFully(ByteArray(12))
            check(input)
        }
    }

    private fun socksRequest(lastOctet: Int): ByteArray =
        byteArrayOf(
            5, 1, 0, 5, 1, 0, 1, 149.toByte(), 154.toByte(), 167.toByte(), lastOctet.toByte(), 1, 187.toByte(),
        )

    private fun initAndPacket(dc: Int = 2): Pair<ByteArray, ByteArray> {
        val header = ByteArray(64) { it.toByte() }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.update(ByteArray(64))
        for (index in 56..59) header[index] = (stream[index].toInt() xor 0xef).toByte()
        header[60] = (stream[60].toInt() xor (dc and 0xff)).toByte()
        header[61] = (stream[61].toInt() xor ((dc shr 8) and 0xff)).toByte()
        return header to cipher.update(byteArrayOf(2) + ByteArray(8))
    }
}
