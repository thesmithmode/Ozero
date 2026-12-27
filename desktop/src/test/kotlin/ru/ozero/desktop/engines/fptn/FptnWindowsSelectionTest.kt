package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

@EnabledOnOs(OS.WINDOWS)
class FptnWindowsSelectionTest {
    @Test
    fun `Windows automatic selection retires losing process before creating tunnel`() {
        val launched = CountDownLatch(2)
        val loser = ExitingHost(
            eventStream = object : InputStream() {
                override fun read(): Int {
                    launched.await()
                    CountDownLatch(1).await()
                    return -1
                }
            },
        )
        val ready = (
            """{"event":"AUTHENTICATED"}
{"event":"READY","interfaceName":"ozero-fptn","mtu":1420,"addresses":["10.7.0.2/32"],"tunnelRoutes":["0.0.0.0/1","128.0.0.0/1"],"bypassRoutes":["192.0.2.1/32"],"dnsServers":["1.1.1.1","8.8.8.8"]}
"""
            ).byteInputStream()
        val winner = ExitingHost(
            eventStream = object : InputStream() {
                override fun read(): Int {
                    launched.await()
                    return ready.read()
                }
            },
        )
        val children = java.util.concurrent.ConcurrentLinkedQueue(listOf(loser, winner))
        val device = object : PacketTunnelDevice {
            override val name = "ozero-fptn"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() = Unit
        }
        FptnDesktopConnection.forWindowsPacketTesting(
            tunInterfaceExists = { false },
            resolveServerIpv4 = { "192.0.2.1" },
            launch = {
                launched.countDown()
                checkNotNull(children.poll())
            },
            tunnelFactory = {
                assertFalse(loser.isAlive)
                assertTrue(winner.isAlive)
                WindowsFptnTunnel(device, AutoCloseable {})
            },
            relayFactory = { _, observed ->
                assertSame(winner, observed)
                object : WindowsFptnRelay {
                    override val port = 24001
                    override val failure = CompletableFuture<Throwable>()
                    override fun secretHex() = "a".repeat(64)
                    override fun close() = Unit
                }
            },
        ).use { connection ->
            val token = FptnDesktopToken(1, "user", "password", emptyList())
            val server = FptnDesktopServer("one", "one.test", 443, "fingerprint", null)
            val result = connection.connectEgressAsync(
                token, listOf(server, server.copy(name = "two")), "example.test", automatic = true,
            ).get(5, TimeUnit.SECONDS)
            assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
            assertEquals(1, loser.controlLines().size)
            assertEquals(2, winner.controlLines().size)
            assertEquals(10_000, winner.request().getInt("loginTimeoutMs"))
        }
    }

    private class ExitingHost(
        errorCode: Int? = null,
        private val waitFailures: Int = 0,
        eventStream: InputStream? = null,
    ) : Process() {
        var waits = 0

        @Volatile var alive = true

        private val control = ByteArrayOutputStream()
        fun request(): JSONObject = JSONObject(control.toString(Charsets.UTF_8).substringBefore('\n'))
        fun controlLines(): List<String> =
            control.toString(Charsets.UTF_8).lineSequence().filter(String::isNotEmpty).toList()
        fun continuation(): JSONObject =
            JSONObject(control.toString(Charsets.UTF_8).substringAfter('\n').substringBefore('\n'))
        private val exit = CompletableFuture<Process>()
        private val events = eventStream ?: if (errorCode != null) {
            ("""{"event":"AUTHENTICATED"}""" + "\n" + """{"event":"ERROR","code":$errorCode}""").byteInputStream()
        } else {
            """
            {"event":"AUTHENTICATED"}
            {"event":"READY","interfaceName":"ozero-fptn","mtu":1420,"addresses":["10.7.0.2/32"],"tunnelRoutes":["0.0.0.0/1","128.0.0.0/1"],"bypassRoutes":["192.0.2.1/32"],"dnsServers":["1.1.1.1","8.8.8.8"]}
            """.trimIndent().byteInputStream()
        }
        override fun isAlive() = alive
        override fun getOutputStream() = control
        override fun getInputStream() = events
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun onExit() = exit
        override fun waitFor() = 1
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(10L, unit.toSeconds(timeout))
            if (++waits <= waitFailures) return false
            alive = false
            return true
        }
        override fun exitValue() = 1
        override fun destroy() {
            alive = false
        }
    }
}
