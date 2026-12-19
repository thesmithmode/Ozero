package ru.ozero.desktop

import java.util.concurrent.TimeUnit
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
    fun `state wait returns the exact settled failure and ignores a pending or mismatched state`() {
        val states = ArrayDeque(
            listOf(
                snapshot.copy(operationPending = true),
                snapshot.copy(state = DesktopWarpConnection.State.STOPPED),
                snapshot,
            ),
        )
        val actual = WarpReadinessDiagnostics.awaitState(states::removeFirst, DesktopWarpConnection.State.FAILED)
        assertSame(snapshot, actual)
        assertTrue(states.isEmpty())
    }

    @Test
    fun `an elapsed deadline cannot accept a late stopped snapshot`() {
        val ticks = ArrayDeque(listOf(0L, TimeUnit.SECONDS.toNanos(3)))
        val failure = assertThrows(IllegalStateException::class.java) {
            WarpReadinessDiagnostics.awaitState(
                { error("Unexpected read after timeout") },
                DesktopWarpConnection.State.STOPPED,
                ticks::removeFirst,
            )
        }
        assertTrue(failure.message.orEmpty().contains("expected state transition"))
    }

    @Test
    fun `failed stop cannot prevent client and scope release or mask the startup error`() {
        val events = mutableListOf<String>()
        val clientFailure = IllegalStateException("client")
        val scopeFailure = IllegalStateException("scope")
        WarpReadinessDiagnostics.cleanup(
            failure,
            stop = {
                events += "stop"
                false
            },
            client = AutoCloseable {
                events += "client"
                throw clientFailure
            },
            brokerScope = AutoCloseable {
                events += "scope"
                throw scopeFailure
            },
        )
        assertEquals(listOf("stop", "client", "scope"), events)
        assertEquals("The WARP timeout smoke connection did not close", failure.suppressed.first().message)
        assertEquals(listOf(clientFailure, scopeFailure), failure.suppressed.drop(1))
    }

    @Test
    fun `unconfirmed stop fails an otherwise successful check even when broker cleanup succeeds`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            WarpReadinessDiagnostics.cleanup(null, { false }, AutoCloseable {}, AutoCloseable {})
        }
        assertEquals("The WARP timeout smoke cleanup failed", failure.message)
        assertEquals("The WARP timeout smoke connection did not close", failure.cause?.message)
        WarpReadinessDiagnostics.cleanup(null, { true }, AutoCloseable {}, AutoCloseable {})
    }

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
