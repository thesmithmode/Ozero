package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.BindException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket

class DesktopLoopbackPortsAllocationRegressionTest {
    @Test
    fun `TCP collision switches to UDP candidates`() {
        var tcpCalls = 0
        var udpCalls = 0
        val port = DesktopLoopbackPorts.allocate(
            tcpProbe = {
                tcpCalls++
                throw BindException("UDP occupied")
            },
            udpProbe = {
                udpCalls++
                if (udpCalls == 1) throw BindException("TCP occupied") else 43210
            },
        )
        assertEquals(43210, port)
        assertEquals(1, tcpCalls)
        assertEquals(2, udpCalls)
    }

    @Test
    fun `TCP collision respects the attempt budget`() {
        val failure = BindException("last collision")
        var udpCalls = 0
        val thrown = assertThrows(BindException::class.java) {
            DesktopLoopbackPorts.allocate(
                tcpProbe = { throw BindException("first collision") },
                udpProbe = {
                    udpCalls++
                    throw failure
                },
            )
        }
        assertSame(failure, thrown)
        assertEquals(2, udpCalls)
    }

    @Test
    fun `TCP collision falls back to the real UDP probe`() {
        val port = DesktopLoopbackPorts.allocate(tcpProbe = { throw BindException("UDP occupied") })
        val address = InetAddress.getByName("127.0.0.1")
        DatagramSocket(port, address).use {
            ServerSocket(port, 1, address).use { tcp -> assertFalse(tcp.isClosed) }
        }
    }

    @Test
    fun `other failures and interruption are propagated without retry`() {
        var udpCalls = 0
        val failure = IOException("unexpected")
        val thrown = assertThrows(IOException::class.java) {
            DesktopLoopbackPorts.allocate(
                tcpProbe = { throw failure },
                udpProbe = {
                    udpCalls++
                    1
                },
            )
        }
        assertSame(failure, thrown)
        assertEquals(0, udpCalls)
        try {
            assertThrows(InterruptedException::class.java) {
                DesktopLoopbackPorts.allocate(
                    tcpProbe = {
                        Thread.currentThread().interrupt()
                        throw BindException("collision")
                    },
                    udpProbe = {
                        udpCalls++
                        1
                    },
                )
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(0, udpCalls)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `UDP candidate checks TCP and releases both sockets on success and collision`() {
        val address = InetAddress.getByName("127.0.0.1")
        val port = DesktopLoopbackPorts.allocate()
        ServerSocket(port, 1, address).use {
            assertThrows(BindException::class.java) { DesktopLoopbackPorts.probeUdpFirst(port) }
            DatagramSocket(port, address).use { udp -> assertFalse(udp.isClosed) }
        }
        assertEquals(port, DesktopLoopbackPorts.probeUdpFirst(port))
        DatagramSocket(port, address).use {
            ServerSocket(port, 1, address).use { tcp -> assertFalse(tcp.isClosed) }
        }
    }
}
