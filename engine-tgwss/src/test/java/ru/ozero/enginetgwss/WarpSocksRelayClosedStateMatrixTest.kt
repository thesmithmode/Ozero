package ru.ozero.enginetgwss

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WarpSocksRelayClosedStateMatrixTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun `closed relay returns general failure when it owns the SOCKS reply`() {
        withSocketPair { client, relaySocket ->
            val relay = WarpSocksRelay(port = 9_999).apply { close() }

            relay.relay(relaySocket, DataInputStream(relaySocket.getInputStream()), request())

            assertArrayEquals(
                byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0),
                ByteArray(10).also { DataInputStream(client.getInputStream()).readFully(it) },
            )
        }
    }

    @Test
    fun `closed relay does not send a second SOCKS reply after a prefixed handshake`() {
        withSocketPair { client, relaySocket ->
            val relay = WarpSocksRelay(port = 9_999).apply { close() }

            relay.relay(
                relaySocket,
                DataInputStream(relaySocket.getInputStream()),
                request(),
                prefix = byteArrayOf(1, 2, 3),
            )

            assertEquals(0, client.getInputStream().available())
        }
    }

    private fun request() = SocksRequest(
        command = 1,
        address = byteArrayOf(203.toByte(), 0, 113, 8),
        port = 443,
        type = 1,
    )

    private fun withSocketPair(block: (Socket, Socket) -> Unit) {
        ServerSocket(0, 1, loopback).use { server ->
            Socket(loopback, server.localPort).use { client ->
                server.accept().use { relaySocket -> block(client, relaySocket) }
            }
        }
    }
}
