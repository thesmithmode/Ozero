package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.Socket
import java.net.UnknownHostException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WarpRoutedSocksResolutionFailureTest {
    @Test
    fun `TCP CONNECT fails closed when secure hostname resolution fails`() {
        var lookupCount = 0
        var policyCheckCount = 0
        val confirmed = java.util.concurrent.atomic.AtomicInteger()
        val server = WarpRoutedSocksServer(
            { true },
            hostnameResolver = {
                lookupCount++
                throw UnknownHostException("Pinned DoH unavailable")
            },
            destinationAllowed = {
                policyCheckCount++
                true
            },
            onConfirmedWarpTcp = { confirmed.incrementAndGet() },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectDomainRequest("unavailable.example", 443))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(4, input.readUnsignedByte())
                input.readFully(ByteArray(8))
            }
            assertEquals(1, lookupCount)
            assertEquals(0, policyCheckCount)
            assertEquals(0, confirmed.get())
        } finally {
            server.close()
        }
    }
}
