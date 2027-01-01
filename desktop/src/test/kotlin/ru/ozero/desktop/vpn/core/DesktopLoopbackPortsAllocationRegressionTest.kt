package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `TCP collision uses real UDP probes within its attempt budget`(keepUdpOccupied: Boolean) {
        val address = InetAddress.getByName("127.0.0.1")
        val candidate = DesktopLoopbackPorts.allocate()
        ServerSocket(candidate, 1, address).use { heldTcp ->
            DatagramSocket(candidate, address).use { heldUdp ->
                verifyFallback(heldTcp, heldUdp, keepUdpOccupied)
            }
        }
    }

    private fun verifyFallback(heldTcp: ServerSocket, heldUdp: DatagramSocket, keepUdpOccupied: Boolean) {
        val candidate = heldTcp.localPort
        val address = heldTcp.inetAddress
        var udpCalls = 0
        fun allocate(): Int = DesktopLoopbackPorts.allocate(
            tcpProbe = { ServerSocket(candidate, 1, address).use { it.localPort } },
            udpProbe = {
                udpCalls++
                when {
                    udpCalls == 1 && keepUdpOccupied -> heldTcp.close()
                    udpCalls == 1 -> heldUdp.close()
                    !keepUdpOccupied -> heldTcp.close()
                }
                DesktopLoopbackPorts.probeUdpFirst(candidate)
            },
        )
        if (keepUdpOccupied) {
            assertThrows(BindException::class.java) { allocate() }
            assertFalse(heldUdp.isClosed)
            assertThrows(BindException::class.java) { DatagramSocket(candidate, address).close() }
            heldUdp.close()
        } else {
            assertEquals(candidate, allocate())
        }
        assertEquals(2, udpCalls)
        DatagramSocket(candidate, address).use {
            ServerSocket(candidate, 1, address).use { tcp -> assertFalse(tcp.isClosed) }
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
