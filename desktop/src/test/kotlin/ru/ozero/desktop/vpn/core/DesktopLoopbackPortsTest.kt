package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class DesktopLoopbackPortsTest {
    @Test
    fun `allocated port is free on loopback and detected once another process binds it`() {
        val port = DesktopLoopbackPorts.allocate()
        assertTrue(port in 1..65_535)
        assertFalse(DesktopLoopbackPorts.isTaken(port))
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use {
            assertTrue(DesktopLoopbackPorts.isTaken(port))
        }
    }

    @Test
    fun `a child that lost its port to another listener is restarted on a fresh port`() {
        val thief = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thief.use {
            val ports = ArrayDeque(listOf(thief.localPort, DesktopLoopbackPorts.allocate()))
            val tried = mutableListOf<Int>()
            val bound = DesktopLoopbackPorts.withFreshPort(allocate = ports::removeFirst) { port ->
                tried += port
                ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
            }
            bound.use { listener ->
                assertEquals(2, tried.size)
                assertEquals(tried.last(), listener.localPort)
                Socket().use { client -> client.connect(InetSocketAddress("127.0.0.1", listener.localPort), 1_000) }
            }
        }
    }

    @Test
    fun `failures unrelated to the port are reported immediately`() {
        var starts = 0
        val failure = IllegalStateException("bad config")
        val thrown = assertThrows(IllegalStateException::class.java) {
            DesktopLoopbackPorts.withFreshPort(allocate = { 40_000 }, isTaken = { false }) {
                starts++
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(1, starts)
    }

    @Test
    fun `port races stop after the attempt budget and interruption is never retried`() {
        var starts = 0
        assertThrows(IllegalStateException::class.java) {
            DesktopLoopbackPorts.withFreshPort(attempts = 3, allocate = { 40_001 }, isTaken = { true }) {
                starts++
                error("taken")
            }
        }
        assertEquals(3, starts)
        starts = 0
        assertThrows(InterruptedException::class.java) {
            DesktopLoopbackPorts.withFreshPort(allocate = { 40_002 }, isTaken = { true }) {
                starts++
                throw InterruptedException()
            }
        }
        assertEquals(1, starts)
        assertThrows(IllegalArgumentException::class.java) {
            DesktopLoopbackPorts.withFreshPort(attempts = 0) { it }
        }
    }
}
