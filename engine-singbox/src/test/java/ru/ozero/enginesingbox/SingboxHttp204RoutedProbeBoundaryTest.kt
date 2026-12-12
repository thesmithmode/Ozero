package ru.ozero.enginesingbox

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class SingboxHttp204RoutedProbeBoundaryTest {

    @Test
    fun `already cancelled probe returns IO without connecting`() {
        val probe = probe()
        val cancellation = RoutedProbeCancellation().also { it.cancel() }

        val failure = assertIs<RoutedProbeResult.Failure>(
            probe.probeUntil(1080, System.nanoTime() + 1_000_000_000L, cancellation),
        )

        assertEquals(RoutedProbeResult.Reason.IO, failure.reason)
    }

    @Test
    fun `expired deadline reports socks not ready without connecting`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val failure = assertIs<RoutedProbeResult.Failure>(
                probe().probeUntil(server.localPort, System.nanoTime() - 1L),
            )

            assertEquals(RoutedProbeResult.Reason.SOCKS_NOT_READY, failure.reason)
            assertEquals(-1L, probe().probeLatencyMsUntil(server.localPort, System.nanoTime() - 1L))
        }
    }

    @Test
    fun `unsupported endpoint is rejected before making a target request`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val accepted = thread(start = true, isDaemon = true) {
                runCatching { server.accept().use { } }
            }
            val failure = assertIs<RoutedProbeResult.Failure>(
                probe(URL("http://probe.example/not-supported"))
                    .probeUntil(server.localPort, System.nanoTime() + 1_000_000_000L),
            )
            accepted.join(1_000)

            assertEquals(RoutedProbeResult.Reason.UNEXPECTED_RESPONSE, failure.reason)
            assertTrue(failure.safeDetail.orEmpty().contains("unsupported-response"))
        }
    }

    private fun probe(url: URL = URL("http://probe.example/generate_204")) =
        SingboxHttp204RoutedProbe(
            probeUrl = url,
            fallbackProbeUrls = emptyList(),
            timeoutMs = 1_000,
        )
}
