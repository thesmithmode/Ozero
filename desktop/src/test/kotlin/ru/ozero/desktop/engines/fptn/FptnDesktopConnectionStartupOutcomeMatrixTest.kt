package ru.ozero.desktop.engines.fptn

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnDesktopConnectionStartupOutcomeMatrixTest {
    @ParameterizedTest(name = "startup outcome {0}")
    @MethodSource("startupOutcomes")
    fun `startup outcome exposes the matching lifecycle state and safe error`(
        label: String,
        failureMessage: String?,
        expectedResult: FptnDesktopConnection.StartAttemptResult,
        expectedState: DesktopVpnController.State,
        expectedError: String?,
    ) {
        val failure = failureMessage?.let(::IllegalStateException)
        val fixture = if (failure == null) SessionFixture() else null
        val connection = FptnDesktopConnection(tunInterfaceExists = { true }).apply {
            runnerStarterForTests = { _, _, _, _, _ ->
                if (failure != null) throw failure
                requireNotNull(fixture).session
            }
        }

        try {
            assertEquals(
                expectedResult,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            assertEquals(expectedState, snapshot.state, label)
            assertFalse(snapshot.operationPending, label)
            assertEquals(expectedError, snapshot.errorMessage, label)
            if (failure == null) {
                assertNull(snapshot.diagnosticFailure, label)
            } else {
                assertSame(failure, snapshot.diagnosticFailure, label)
            }
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private class SessionFixture {
        private val workspace: Path = Files.createTempDirectory("ozero-fptn-startup-outcome")
        val session = FptnRunnerSession(
            process = MatrixProcess(),
            eventReader = BufferedReader(StringReader("")),
            controlInput = ByteArrayOutputStream(),
            routeLease = AutoCloseable {},
            tunLease = AutoCloseable {},
            workspace = workspace,
            egressTarget = null,
        )
    }

    private class MatrixProcess : Process() {
        @Volatile private var alive = true
        private val completed = CompletableFuture<Process>()

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int { finish(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean { finish(); return true }
        override fun exitValue(): Int { check(!alive); return 0 }
        override fun destroy() = finish()
        override fun destroyForcibly(): Process = apply { finish() }
        override fun isAlive(): Boolean = alive
        override fun onExit(): CompletableFuture<Process> = completed

        private fun finish() {
            alive = false
            completed.complete(this)
        }
    }

    private companion object {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)

        @JvmStatic
        fun startupOutcomes(): Stream<Arguments> = Stream.of(
            Arguments.of(
                "active startup",
                null,
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
                null,
            ),
            Arguments.of(
                "authentication failure",
                "FPTN authentication failed",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Проверьте токен и выбранный сервер FPTN.",
            ),
            Arguments.of(
                "server resolution failure",
                "FPTN server could not be reached",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Не удалось подключиться к серверу FPTN.",
            ),
            Arguments.of(
                "tunnel startup failure",
                "FPTN tunnel could not start",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Не удалось запустить FPTN туннель.",
            ),
            Arguments.of(
                "cleanup failure",
                "Не удалось полностью остановить FPTN или очистить маршруты. Повторите отключение.",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Не удалось полностью остановить FPTN или очистить маршруты. Повторите отключение.",
            ),
            Arguments.of(
                "unknown internal failure",
                "internal detail token=private",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Не удалось подключить FPTN. Проверьте настройки и повторите попытку.",
            ),
        )
    }
}
