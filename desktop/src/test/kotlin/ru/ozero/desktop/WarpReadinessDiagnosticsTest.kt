package ru.ozero.desktop

import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

class WarpReadinessDiagnosticsTest {
    private val failure = IllegalStateException("readiness timed out", IllegalStateException(TimeoutException()))
    private val snapshot = DesktopWarpConnection.Snapshot(
        state = DesktopWarpConnection.State.FAILED,
        operationPending = false,
        errorMessage = "Safe timeout",
        activeProfileName = null,
        peerHandshakeConfirmed = false,
        receivedBytes = null,
        sentBytes = null,
        diagnosticFailure = failure,
    )

    @Test
    fun `missing UI message and redundant authorization are diagnosed separately`() {
        WarpReadinessDiagnostics.verifyReadinessFailure(snapshot)
        for (message in listOf(null, " ", "REQUEST DISMISSED")) {
            val error = assertThrows(IllegalStateException::class.java) {
                WarpReadinessDiagnostics.verifyReadinessFailure(snapshot.copy(errorMessage = message))
            }
            val expected = if (message.isNullOrBlank()) "safe error" else "dismissed-authorization"
            assertTrue(error.message.orEmpty().contains(expected))
        }
    }

    @Test
    fun `wrong broker failure reports available nested causes without assuming they exist`() {
        val root = IllegalArgumentException("root")
        val nested = IllegalStateException("inner", root)
        for (cause in listOf(null, IllegalStateException(), nested, IllegalStateException("outer", nested))) {
            val error = assertThrows(IllegalStateException::class.java) {
                WarpReadinessDiagnostics.verifyReadinessFailure(snapshot.copy(diagnosticFailure = cause))
            }
            val message = error.message.orEmpty()
            assertTrue(message.contains("actual=${cause?.javaClass?.name}"))
            assertTrue(message.contains("cause=${cause?.cause?.javaClass?.name}"))
            assertTrue(message.contains("root=${cause?.cause?.cause?.javaClass?.name}"))
        }
        for (cause in listOf(null, root, nested)) {
            val missing = IllegalStateException("readiness timed out", cause)
            val error = assertThrows(IllegalStateException::class.java) {
                WarpReadinessDiagnostics.verifyReadinessFailure(snapshot.copy(diagnosticFailure = missing))
            }
            assertTrue(error.message.orEmpty().contains("timeout cause"))
        }
    }

    @Test
    fun `journal must include reason exception and stack without another authorization`() {
        val parts = listOf(
            "Linux helper session broker readiness timed out",
            "java.util.concurrent.TimeoutException",
            "LinuxHelperSessionBrokerClient.ensureReady",
        )
        val full = parts.joinToString("\n")
        WarpReadinessDiagnostics.verifyReadinessLog(full)
        for (invalid in parts.map { full.replace(it, "") } + "$full\nRequest dismissed") {
            assertThrows(IllegalStateException::class.java) { WarpReadinessDiagnostics.verifyReadinessLog(invalid) }
        }
    }

    @Test
    fun `cleanup keeps the first failure and never suppresses it onto itself`() {
        val first = IllegalStateException("connection")
        val second = IllegalStateException("client")
        WarpReadinessDiagnostics.finishReadinessCleanup(failure, listOf(first, failure, second))
        assertEquals(listOf(first, second), failure.suppressed.toList())
        val combined = assertThrows(IllegalStateException::class.java) {
            WarpReadinessDiagnostics.finishReadinessCleanup(null, listOf(first, second))
        }
        assertSame(first, combined.cause)
        assertSame(second, combined.suppressed.single())
        WarpReadinessDiagnostics.finishReadinessCleanup(null, emptyList())
    }
}
