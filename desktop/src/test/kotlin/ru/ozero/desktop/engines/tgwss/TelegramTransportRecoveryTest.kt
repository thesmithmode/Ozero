package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramTransportRecoveryTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun bindFailureDoesNotPublishAnExitOrPreventRetryWithFreshPort() {
        val attempts = AtomicInteger()
        val proxy = TelegramWssProxy(
            warpPort = 1080,
            warpUsername = "session",
            warpPassword = "sample",
            protectSocket = {
                attempts.incrementAndGet()
                false
            },
        )
        proxy.use {
            ServerSocket().use { occupied ->
                occupied.reuseAddress = false
                occupied.bind(InetSocketAddress(loopback, 0))
                assertThrows(IOException::class.java) { proxy.start(occupied.localPort) }
                assertNull(proxy.exitSignal())
                assertEquals(0, proxy.activeConnections)
                assertTrue(proxy.start() > 0)
                assertFalse(checkNotNull(proxy.exitSignal()).toCompletableFuture().isDone)
            }
        }
        proxy.close()
        assertEquals(0, checkNotNull(proxy.exitSignal()).toCompletableFuture().get(3, TimeUnit.SECONDS))
        assertEquals(0, attempts.get())
    }

    @Test
    fun incompleteCredentialsNeverStartTransportOrAcquireSocket() {
        val attempts = AtomicInteger()
        val invalid = listOf(
            null to "secret",
            "user" to null,
            "" to "secret",
            "user" to "",
            "a".repeat(256) to "secret",
            "user" to "z".repeat(256),
            "user" to "contains space",
        )
        invalid.forEach { (user, secret) ->
            assertThrows(IllegalArgumentException::class.java) {
                TelegramWssProxy(1080, user, secret, protectSocket = {
                    attempts.incrementAndGet()
                    false
                }).close()
            }
        }
        assertEquals(0, attempts.get())
    }

    @Test
    fun synchronousFactoryFailuresReleaseEveryAttemptAndNextClientCanStillConnect() {
        val attempts = AtomicInteger()
        val accepted = LinkedBlockingQueue<Channel>()
        val count = TelegramDestination(2, false).hosts.size
        val factory = WebSocket.Factory { request, listener ->
            if (attempts.incrementAndGet() <= count) throw IllegalStateException("transport unavailable")
            Channel(request, listener).also { channel ->
                channel.open()
                accepted.offer(channel)
            }
        }
        TelegramWssProxy(factory, closeTransport = {}).use { proxy ->
            val port = proxy.start()
            client(port) { socket ->
                assertEquals(-1, socket.getInputStream().read())
                assertEquals(count, attempts.get())
                assertEquals(0L, proxy.bytesOut)
            }
            client(port) { socket ->
                val winner = checkNotNull(accepted.poll(5, TimeUnit.SECONDS))
                assertEquals(1, winner.sendCount.get())
                assertEquals(TelegramInit.SIZE.toLong(), proxy.bytesOut)
                winner.listener.onClosed(winner, 1000, "done")
                assertEquals(-1, socket.getInputStream().read())
            }
            assertEquals(count + 1, attempts.get())
        }
    }

    @Test
    fun rejectedInitAndOutOfOrderCallbacksCannotStealWinnerOrInjectBytes() {
        val attempts = LinkedBlockingQueue<Channel>()
        val factory = WebSocket.Factory { request, listener ->
            Channel(request, listener).also { attempts.offer(it) }
        }
        TelegramWssProxy(factory, closeTransport = {}).use { proxy ->
            client(proxy.start()) { socket ->
                val rejected = checkNotNull(attempts.poll(5, TimeUnit.SECONDS))
                val early = checkNotNull(attempts.poll(5, TimeUnit.SECONDS))
                val winner = checkNotNull(attempts.poll(5, TimeUnit.SECONDS))
                rejected.accept = false
                rejected.open()
                rejected.listener.onFailure(rejected, IOException("repeated failure"), null)
                assertTrue(rejected.cancelled.await(5, TimeUnit.SECONDS))
                early.listener.onMessage(early, byteArrayOf(99).toByteString())
                early.open()
                assertTrue(early.cancelled.await(5, TimeUnit.SECONDS))
                assertEquals(0, early.sendCount.get())
                assertEquals(0L, proxy.bytesIn)
                assertEquals(0L, proxy.bytesOut)
                winner.open()
                rejected.open()
                early.listener.onClosed(early, 1000, "late")
                winner.listener.onMessage(winner, byteArrayOf(7, 8).toByteString())
                assertArrayEquals(byteArrayOf(7, 8), socket.getInputStream().readNBytes(2))
                assertEquals(2L, proxy.bytesIn)
                assertEquals(TelegramInit.SIZE.toLong(), proxy.bytesOut)
                assertEquals(1, rejected.sendCount.get())
                assertEquals(1, winner.sendCount.get())
                winner.listener.onClosing(winner, 1000, "finished")
                assertEquals(-1, socket.getInputStream().read())
                winner.listener.onMessage(winner, byteArrayOf(9).toByteString())
                assertEquals(2L, proxy.bytesIn)
                assertEquals(0, proxy.activeConnections)
            }
        }
    }

    @Test
    fun shutdownCancelsEveryPendingAttemptAndIgnoresSubsequentOpenCallbacks() {
        val attempts = LinkedBlockingQueue<Channel>()
        val closes = AtomicInteger()
        val factory = WebSocket.Factory { request, listener ->
            Channel(request, listener).also { attempts.offer(it) }
        }
        TelegramWssProxy(factory, closeTransport = { closes.incrementAndGet() }).use { proxy ->
            client(proxy.start()) { socket ->
                val pending = TelegramDestination(2, false).hosts.map {
                    checkNotNull(attempts.poll(5, TimeUnit.SECONDS))
                }
                proxy.close()
                assertEquals(-1, socket.getInputStream().read())
                pending.forEach { channel ->
                    assertTrue(channel.cancelled.await(5, TimeUnit.SECONDS))
                    channel.open()
                    assertEquals(0, channel.sendCount.get())
                }
                assertEquals(0L, proxy.bytesOut)
                assertEquals(0, proxy.activeConnections)
            }
        }
        assertEquals(1, closes.get())
    }

    private fun client(port: Int, block: (Socket) -> Unit) {
        Socket(loopback, port).use { client ->
            client.soTimeout = 5000
            val output = client.getOutputStream()
            val input = client.getInputStream()
            output.write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0), input.readNBytes(2))
            val address = InetAddress.getByName("149.154.167.50").address
            output.write(byteArrayOf(5, 1, 0, 1) + address + byteArrayOf(1, 187.toByte()))
            assertArrayEquals(byteArrayOf(5, 0, 0, 1) + ByteArray(6), input.readNBytes(10))
            val header = ByteArray(TelegramInit.SIZE) { it.toByte() }
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(header.copyOfRange(8, 40), "AES"),
                IvParameterSpec(header.copyOfRange(40, 56)),
            )
            val stream = cipher.doFinal(ByteArray(header.size))
            for (i in 56..59) header[i] = (stream[i].toInt() xor 0xef).toByte()
            header[60] = (stream[60].toInt() xor 2).toByte()
            header[61] = stream[61]
            output.write(header)
            block(client)
        }
    }

    private class Channel(private val request: Request, val listener: WebSocketListener) : WebSocket {
        val sendCount = AtomicInteger()
        val cancelled = CountDownLatch(1)
        var accept = true

        fun open() {
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .header("Sec-WebSocket-Protocol", "binary")
                .build()
            listener.onOpen(this, response)
        }

        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = false
        override fun send(bytes: ByteString): Boolean {
            sendCount.incrementAndGet()
            return accept
        }

        override fun close(code: Int, reason: String?) = true
        override fun cancel() = cancelled.countDown()
    }
}
