package ru.ozero.enginefptn

import io.mockk.every
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FptnEngineFailureClassificationTest : FptnEngineTestFixture() {

    @Test
    fun `auth failure classifier maps startup failure reasons`() {
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(401, "", "")),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(403, "", "")),
        )
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            classifyFptnAuthFailure(FptnNativeResponse(608, "", "Operation timeout")),
        )
        assertEquals(
            FptnEngine.FPTN_DNS_FAILED,
            classifyFptnAuthFailure(error = "UnknownHostException resolve failed"),
        )
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            classifyFptnAuthFailure(FptnNativeResponse(500, "", "internal server error")),
        )
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            classifyFptnAuthFailure(FptnNativeResponse(302, "", "")),
        )
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            classifyFptnAuthFailure(),
        )
    }

    @Test
    fun `auth failure classifier maps text signals without response code`() {
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(error = "authentication failed"),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(body = "invalid token"),
        )
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            classifyFptnAuthFailure(error = "timed out while reading"),
        )
        assertEquals(
            FptnEngine.FPTN_DNS_FAILED,
            classifyFptnAuthFailure(exceptionName = "UnresolvedAddressException"),
        )
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            classifyFptnAuthFailure(error = "connection reset"),
        )
    }

    @Test
    fun `auth failure classifier maps remaining dns and timeout aliases`() {
        listOf(
            "operation timeout",
            "Timeout while waiting",
            "request TIMED OUT",
        ).forEach { signal ->
            assertEquals(FptnEngine.FPTN_AUTH_TIMEOUT, classifyFptnAuthFailure(error = signal))
        }
        listOf(
            "dns lookup failed",
            "NoDataException nodename nor servname",
            "resolve server failed",
            "host unresolved",
        ).forEach { signal ->
            assertEquals(FptnEngine.FPTN_DNS_FAILED, classifyFptnAuthFailure(error = signal))
        }
    }

    @Test
    fun `auth failure classifier maps every token rejection alias before timeout and dns`() {
        listOf(
            "unauthorized",
            "forbidden",
            "auth failed",
            "Authentication Failed",
        ).forEach { signal ->
            assertEquals(FptnEngine.FPTN_TOKEN_REJECTED, classifyFptnAuthFailure(error = signal))
        }
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(error = "forbidden timeout dns"),
        )
    }

    @Test
    fun `auth failure classifier prefers response code over ambiguous text`() {
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(403, "timeout", "dns")),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(608, "invalid token", "")),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(502, "forbidden", "")),
        )
    }

    @Test
    fun `auth failure classifier keeps timeout on HTTP 200 responses`() {
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            classifyFptnAuthFailure(FptnNativeResponse(200, "operation timeout", "temporary network issue")),
        )
    }

    @Test
    fun `auth failure classifier maps text signals before generic non-success code`() {
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            classifyFptnAuthFailure(FptnNativeResponse(500, "operation timeout", "dns unresolved")),
        )
        assertEquals(
            FptnEngine.FPTN_DNS_FAILED,
            classifyFptnAuthFailure(FptnNativeResponse(500, "", "nodename nor servname")),
        )
    }

    @Test
    fun `startup failure reason covers unknown fallback and single candidate wrapping`() {
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            startupFptnFailureReason(listOf("unexpected"), candidateCount = 1),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_API_ERROR}",
            startupFptnFailureReason(listOf("unexpected"), candidateCount = 2),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_TOKEN_REJECTED),
                candidateCount = 2,
            ),
        )
    }

    @Test
    fun `startup failure reason wraps empty failure list for multi candidates`() {
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_AUTH_TIMEOUT}",
            startupFptnFailureReason(emptyList(), candidateCount = 4),
        )
    }

    @Test
    fun `manual and auto policies expose their distinct retry limits`() {
        assertEquals(2, FptnEngine.MANUAL_AUTH_MAX_ATTEMPTS)
        assertEquals(2, FptnEngine.AUTO_AUTH_MAX_ATTEMPTS)
        assertEquals(15, FptnEngine.AUTH_TIMEOUT_S)
        assertEquals(10, FptnEngine.AUTO_AUTH_CANDIDATE_TIMEOUT_S)
    }

    @Test
    fun `auto scan helper leaves small candidate lists unchanged`() {
        val candidates = listOf(server("S1"), server("S2"))

        assertEquals(candidates, fptnAutoAuthCandidates(candidates))
    }

    @Test
    fun `startup failure reason prefers dns before api and timeout after api`() {
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            startupFptnFailureReason(emptyList(), candidateCount = 1),
        )
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_AUTH_TIMEOUT),
                candidateCount = 1,
            ),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_DNS_FAILED}",
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_DNS_FAILED),
                candidateCount = 2,
            ),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_API_ERROR}",
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_API_ERROR),
                candidateCount = 2,
            ),
        )
    }

    @Test
    fun `fptn tun streams close swallows every stream close failure`() {
        var inputClosed = false
        var outputClosed = false
        val streams = FptnTunStreams(
            pfd = null,
            input = object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun close() {
                    inputClosed = true
                    throw IOException("input close")
                }
            },
            output = object : ByteArrayOutputStream() {
                override fun close() {
                    outputClosed = true
                    throw IOException("output close")
                }
            },
        )

        streams.close()

        assertTrue(inputClosed)
        assertTrue(outputClosed)
    }
}
