package ru.ozero.enginetgwss

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class WarpSocksUdpLifecycleTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun `closing client control stream releases upstream association`() {
        withAssociation { client, upstream ->
            client.shutdownOutput()
            assertEquals(-1, upstream.getInputStream().read())
        }
    }

    @Test
    fun `closing upstream control stream releases client association`() {
        withAssociation { client, upstream ->
            upstream.shutdownOutput()
            assertEquals(-1, client.getInputStream().read())
        }
    }

    private fun withAssociation(action: (Socket, Socket) -> Unit) {
        ServerSocket(0, 1, loopback).use { upstreamServer ->
            ServerSocket(0, 1, loopback).use { clientServer ->
                upstreamServer.soTimeout = 5000
                clientServer.soTimeout = 5000
                WarpSocksRelay(upstreamServer.localPort).use { relay ->
                    connectClient(relay, clientServer, upstreamServer, action)
                }
            }
        }
    }

    private fun connectClient(
        relay: WarpSocksRelay,
        clientServer: ServerSocket,
        upstreamServer: ServerSocket,
        action: (Socket, Socket) -> Unit,
    ) {
        Socket(loopback, clientServer.localPort).use { client ->
            client.soTimeout = 5000
            clientServer.accept().use { relayClient ->
                runAssociation(relay, client, relayClient, upstreamServer, action)
            }
        }
    }

    private fun runAssociation(
        relay: WarpSocksRelay,
        client: Socket,
        relayClient: Socket,
        upstreamServer: ServerSocket,
        action: (Socket, Socket) -> Unit,
    ) {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val task = worker.submit {
                relay.relay(
                    relayClient,
                    DataInputStream(relayClient.getInputStream()),
                    SocksRequest(3, ByteArray(4), 0, 1),
                )
            }
            upstreamServer.accept().use { upstream ->
                upstream.soTimeout = 5000
                verifyAssociationHandshake(client, upstream)
                action(client, upstream)
                task.get(5, TimeUnit.SECONDS)
            }
        } finally {
            relayClient.close()
            relay.close()
            worker.shutdownNow()
        }
    }

    private fun verifyAssociationHandshake(client: Socket, upstream: Socket) {
        val input = DataInputStream(upstream.getInputStream())
        assertContentEquals(
            byteArrayOf(5, 1, 0),
            ByteArray(3).also { input.readFully(it) },
        )
        upstream.getOutputStream().write(byteArrayOf(5, 0))
        assertContentEquals(
            byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0),
            ByteArray(10).also { input.readFully(it) },
        )
        val response = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 1)
        upstream.getOutputStream().write(response)
        assertContentEquals(
            response,
            ByteArray(10).also { DataInputStream(client.getInputStream()).readFully(it) },
        )
    }
}
