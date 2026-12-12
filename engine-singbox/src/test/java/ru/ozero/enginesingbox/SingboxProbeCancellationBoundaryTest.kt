package ru.ozero.enginesingbox

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import org.junit.jupiter.api.Test

class SingboxProbeCancellationBoundaryTest {
    @Test
    fun `cancelling during the first SOCKS greeting prevents fallback and discards endpoint errors`() {
        val probe = SingboxHttp204RoutedProbe(
            probeUrl = URL("http://primary.invalid/generate_204"),
            fallbackProbeUrls = listOf(URL("http://secondary.invalid/generate_204")),
        )
        val cancellation = RoutedProbeCancellation()
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val peer = CompletableFuture.runAsync {
                listener.accept().use { readiness ->
                    readiness.soTimeout = 5_000
                    assertEquals(-1, readiness.getInputStream().read())
                }
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    assertEquals(5, socket.getInputStream().read())
                    cancellation.cancel()
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            val result = probe.probeUntil(listener.localPort, deadline, cancellation)
            peer.get(10, TimeUnit.SECONDS)
            assertEquals(RoutedProbeResult.Failure(RoutedProbeResult.Reason.IO), result)
        }
    }

    @Test
    fun `a different Microsoft path cannot satisfy the connectivity check`() {
        val probe = SingboxHttp204RoutedProbe(
            probeUrl = URL("http://www.msftconnecttest.com/login?private"),
            fallbackProbeUrls = emptyList(),
        )
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val failure = assertIs<RoutedProbeResult.Failure>(probe.probeUntil(listener.localPort, deadline))
            assertEquals(RoutedProbeResult.Reason.UNEXPECTED_RESPONSE, failure.reason)
            val detail = requireNotNull(failure.safeDetail)
            assertContains(detail, "dominant=unsupported-response")
            assertContains(detail, "sampleEndpoint=msft")
            assertFalse(detail.contains("private"))
        }
    }
}
