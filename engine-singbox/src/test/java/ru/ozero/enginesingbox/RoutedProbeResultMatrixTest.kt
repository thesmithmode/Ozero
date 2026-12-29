package ru.ozero.enginesingbox

import java.io.IOException
import java.net.Socket
import java.net.SocketException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.RoutedProbeResult.Reason
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RoutedProbeResultMatrixTest {
    @Test
    fun onlyConfirmedRoutedFailuresCanSuppressAnAutoCandidate() {
        val confirmed = setOf(
            Reason.TLS_CERTIFICATE, Reason.TLS_HANDSHAKE, Reason.TLS,
            Reason.REMOTE_CLOSED, Reason.TIMEOUT, Reason.UNEXPECTED_RESPONSE,
        )
        assertEquals(confirmed, Reason.entries.filter { it.confirmedNetworkFailure }.toSet())
    }

    @Test
    fun cancellationDuringRegistrationClosesSocketBeforeOperationCanRun() {
        val cancellation = RoutedProbeCancellation()
        val socket = object : Socket() {
            override fun hashCode(): Int {
                cancellation.cancel()
                return 17
            }
        }
        assertFailsWith<SocketException> {
            cancellation.withSocket(socket) { error("cancelled socket reached operation") }
        }
        assertTrue(socket.isClosed)
        assertTrue(cancellation.isCancelled())
    }

    @Test
    fun failingCloseDoesNotBlockOtherSocketsAndCompletedSocketsAreNotClosedAgain() {
        val cancellation = RoutedProbeCancellation()
        var closes = 0
        val completed = object : Socket() {
            override fun close() {
                closes++
                super.close()
            }
        }
        val broken = object : Socket() {
            override fun close() {
                super.close()
                throw IOException("close failed")
            }
        }
        val other = Socket()
        cancellation.withSocket(completed) { assertTrue(it.isConnected.not()) }
        assertFailsWith<IOException> {
            cancellation.withSocket(broken) {
                cancellation.withSocket(other) {
                    cancellation.cancel()
                    assertTrue(other.isClosed)
                    assertTrue(broken.isClosed)
                }
            }
        }
        assertEquals(1, closes)
    }

    @Test
    fun negativeLatencyIsFailureButZeroLatencyIsValid() = runTest {
        val values = listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)
        val probe = SingboxRoutedProbe { values[it - 1] }
        for ((index, latency) in values.withIndex()) {
            val expected = if (latency < 0) {
                RoutedProbeResult.Failure(Reason.IO)
            } else {
                RoutedProbeResult.Success(latency)
            }
            assertEquals(expected, probe.probe(index + 1))
        }
    }

    @Test
    fun everyDiagnosticTieIsIndependentOfArrivalOrderAndLosesToRepeatedFailure() {
        val priority = listOf(
            Reason.TLS_CERTIFICATE, Reason.SOCKS_REPLY, Reason.DNS, Reason.CONNECT,
            Reason.REMOTE_CLOSED, Reason.TLS_HANDSHAKE, Reason.TLS, Reason.TIMEOUT,
            Reason.UNEXPECTED_RESPONSE, Reason.IO, Reason.SOCKS_NOT_READY,
        )
        assertEquals(Reason.entries.toSet(), priority.toSet())
        for ((index, reason) in priority.withIndex()) {
            val high = RoutedProbeFailureSample(reason, "high", "first", "one")
            for (lower in priority.drop(index + 1)) {
                val low = RoutedProbeFailureSample(lower, "low", "second", "two")
                val expected = RoutedProbeResult.Failure(
                    reason,
                    "endpoints=2 dominant=high counts=high:1,low:1 sampleRoot=first sampleEndpoint=one",
                )
                assertEquals(expected, representativeProbeFailure(listOf(high, low)))
                assertEquals(expected, representativeProbeFailure(listOf(low, high)))
                val majority = representativeProbeFailure(listOf(low, high, low.copy(endpoint = "three")))
                assertEquals(lower, majority.reason)
                assertTrue(majority.safeDetail.orEmpty().endsWith("sampleRoot=second sampleEndpoint=two"))
            }
        }
    }
}
