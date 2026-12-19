package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.shared.routingui.RoutingPresets

class InstalledLinuxPolicyExerciseTest {
    @Test
    fun `lab policy explicitly routes DNS and traffic through the tunnel`(@TempDir directory: Path) {
        val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(directory.resolve("lab-policy.json"))
        assertEquals(RoutingPresets.fullTunnel(), store.loadConfig("Linux"))
    }

    @Test
    fun `the controlled policy session stays unverified after upstream loss until disconnect`() {
        val events = mutableListOf<String>()
        exercise(events)
        assertEquals(
            listOf("connect", "ACTIVE_UNVERIFIED", "probe", "ACTIVE_UNVERIFIED", "disconnect", "STOPPED"),
            events,
        )
    }

    @Test
    fun `rejection or inconsistent runtime state prevents a successful policy result`() {
        val events = mutableListOf<String>()
        val rejected = assertThrows(IllegalStateException::class.java) {
            exercise(events, outcome = StartOutcome.Rejected)
        }
        assertEquals("Policy TUN failed: Rejected", rejected.message)
        assertEquals(listOf("connect"), events)

        events.clear()
        assertThrows(IllegalStateException::class.java) { exercise(events, initial = State.FAILED) }
        assertEquals(listOf("connect", "FAILED"), events)

        events.clear()
        val verified = assertThrows(IllegalStateException::class.java) { exercise(events, afterProbe = State.VERIFIED) }
        assertEquals("A failed data path must not be reported as verified", verified.message)
        assertEquals(listOf("connect", "ACTIVE_UNVERIFIED", "probe", "VERIFIED"), events)
    }

    @Test
    fun `cleanup requires both a successful disconnect and a stopped snapshot`() {
        val events = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) { exercise(events, disconnected = false) }
        assertEquals("Policy TUN cleanup failed", failure.message)
        assertEquals("disconnect", events.last())
        events.clear()
        assertThrows(IllegalStateException::class.java) { exercise(events, finalState = State.STOPPING) }
        assertEquals(listOf("disconnect", "STOPPING"), events.takeLast(2))
    }

    private fun exercise(
        events: MutableList<String>,
        outcome: StartOutcome = StartOutcome.Started,
        initial: State = State.ACTIVE_UNVERIFIED,
        afterProbe: State = State.ACTIVE_UNVERIFIED,
        disconnected: Boolean = true,
        finalState: State = State.STOPPED,
    ) {
        var current = initial
        InstalledLinuxPolicyTunSmoke.exercise(
            connect = { profile ->
                events += "connect"
                assertEquals("127.0.0.1", profile.socksHost)
                assertEquals(1080, profile.socksPort)
                assertEquals(listOf("192.0.2.2"), profile.upstreamHosts)
                outcome
            },
            state = {
                events += current.name
                current
            },
            verify = {
                events += "probe"
                current = afterProbe
            },
            disconnect = {
                events += "disconnect"
                current = finalState
                disconnected
            },
        )
    }

    @Test
    fun `UDP fake IP query omits TCP frame length and accepts the controlled response`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { server ->
            server.soTimeout = 5_000
            val client = FutureTask<String> {
                InstalledLinuxPolicyTunSmoke.queryFakeIp(InetSocketAddress(loopback, server.localPort))
            }
            Thread(client).apply {
                isDaemon = true
                start()
            }
            val request = DatagramPacket(ByteArray(512), 512)
            server.receive(request)
            val response = InstalledDnsProbe.response.drop(2).toByteArray()
            byteArrayOf(198.toByte(), 19, 0, 7).copyInto(response, response.size - 4)
            server.send(DatagramPacket(response, response.size, request.socketAddress))
            assertEquals("198.19.0.7", client.get(5, TimeUnit.SECONDS))
            assertArrayEquals(InstalledDnsProbe.query.drop(2).toByteArray(), request.data.copyOf(request.length))
        }
    }

    @Test
    fun `DNS needs exactly one answer and it must be an IN address`() {
        val response = InstalledDnsProbe.response.drop(2).toByteArray()
        byteArrayOf(198.toByte(), 19, 0, 7).copyInto(response, response.size - 4)
        val questionSize = InstalledDnsProbe.query.size - 2
        val duplicate = (response + response.copyOfRange(questionSize, response.size)).apply { this[7] = 2 }
        val wrongClass = response.copyOf().apply { this[questionSize + 5] = 3 }
        // One A and 255 short NULL records set the high byte of ANCOUNT within the DNS parser's size limit.
        val nullRecord = byteArrayOf(0xc0.toByte(), 12, 0, 10, 0, 1, 0, 0, 0, 60, 0, 0)
        val many = response.copyOf(response.size + 255 * nullRecord.size).apply {
            this[6] = 1
            this[7] = 0
            repeat(255) { nullRecord.copyInto(this, response.size + it * nullRecord.size) }
        }
        for (invalid in listOf(duplicate, wrongClass, many)) {
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.parseFakeIp(invalid)
            }
            assertEquals("Expected one policy DNS answer", failure.message)
        }
    }
}
