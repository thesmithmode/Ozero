package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.UnderlayHandshakeFixture
import ru.ozero.desktop.engines.tgwss.UnderlayHandshakeFixture.Phase

class LinuxTelegramSessionHandshakeTest {
    private fun exchange(
        phase: Phase,
        reply: ByteArray,
        use: (LinuxTelegramUnderlayRelay.Session, InetAddress) -> Unit,
    ) {
        UnderlayHandshakeFixture().use { helper ->
            val stops = AtomicInteger()
            val token = helper.token.copyOf()
            val lease = LinuxHelperSessionLease(
                leaseId = "12345678-1234-4234-8234-123456789abc",
                ready = LinuxHelperReady(ready = "READY", port = helper.port, token = token),
                exitSignal = CompletableFuture(),
            ) { stops.incrementAndGet() }
            val session = LinuxTelegramUnderlayRelay.Session(lease, helper.port, token)
            token.fill(0)
            session.use {
                helper.exchange(phase, reply) { use(session, helper.endpoint) }
                assertEquals(0, stops.get())
            }
            session.close()
            assertEquals(1, stops.get())
            assertThrows(IllegalStateException::class.java) {
                session.socketFactory().createSocket(helper.endpoint, 443)
            }
        }
    }

    @Test
    fun authenticationAndReplyFailuresCloseOnlyThePendingConnection() {
        val cases = listOf(
            Triple(Phase.GREETING, byteArrayOf(5, 0), "rejected SOCKS authentication"),
            Triple(Phase.CREDENTIAL, byteArrayOf(1, 1), "rejected its session credential"),
            Triple(Phase.CONNECT, byteArrayOf(4, 0, 0, 1), "could not connect through the underlay"),
            Triple(Phase.CONNECT, byteArrayOf(5, 1, 0, 1), "could not connect through the underlay"),
            Triple(Phase.CONNECT, byteArrayOf(5, 0, 0, 3, 5, 1, 2), "closed during SOCKS negotiation"),
            Triple(Phase.CONNECT, byteArrayOf(5, 0, 0, 4) + ByteArray(17), "closed during SOCKS negotiation"),
        )
        cases.forEach { (phase, reply, message) ->
            exchange(phase, reply) { session, endpoint ->
                val failure = assertThrows(IOException::class.java) {
                    session.socketFactory().createSocket(endpoint, 443)
                }
                assertTrue(failure.message.orEmpty().contains(message), failure.toString())
            }
        }
    }

    @Test
    fun domainAndIpv6RepliesConsumeExactlyTheBoundEndpointBeforeApplicationBytes() {
        val replies = listOf(
            byteArrayOf(5, 0, 0, 3, 3) + "abc".toByteArray(),
            byteArrayOf(5, 0, 0, 3, 128.toByte()) + ByteArray(128) { 97 },
            byteArrayOf(5, 0, 0, 4) + ByteArray(16),
        )
        replies.forEach { prefix ->
            exchange(Phase.CONNECT, prefix + byteArrayOf(1, 2, 73)) { session, endpoint ->
                session.socketFactory().createSocket(endpoint, 443).use { socket ->
                    assertEquals(0, socket.soTimeout)
                    socket.soTimeout = 3000
                    assertEquals(73, socket.getInputStream().read())
                    assertEquals(-1, socket.getInputStream().read())
                }
            }
        }
    }
}
