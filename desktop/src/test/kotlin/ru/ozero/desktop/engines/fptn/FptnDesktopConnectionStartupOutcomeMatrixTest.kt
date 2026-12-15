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
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.Stream
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnDesktopConnectionStartupOutcomeMatrixTest {
    @ParameterizedTest(name = "runner seam failure {0}")
    @MethodSource("runnerSeamFailures")
    fun `runner seam exception maps to a safe failure state`(
        label: String,
        failureMessage: String?,
        expectedResult: FptnDesktopConnection.StartAttemptResult,
        expectedState: DesktopVpnController.State,
        expectedError: String?,
    ) {
        val failure = failureMessage?.let(::IllegalStateException)
        val fixture = if (failure == null) SessionFixture() else null
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ ->
                if (failure != null) throw failure
                requireNotNull(fixture).session
            },
        )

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

    @ParameterizedTest(name = "native error code {0}")
    @MethodSource("nativeErrorCodes")
    fun `native error event code maps to the expected safe message`(
        code: Int,
        expectedNativeMessage: String,
        expectedUserMessage: String,
    ) {
        val connection = FptnDesktopConnection()
        try {
            val event = invokePrivate(
                connection,
                "readEvent",
                arrayOf(BufferedReader::class.java, Process::class.java),
                BufferedReader(StringReader("{\"event\":\"ERROR\",\"code\":$code}")),
                MatrixProcess(),
            ) as JSONObject
            val nativeMessage = invokePrivate(
                connection,
                "errorForCode",
                arrayOf(Int::class.javaPrimitiveType!!),
                event.optInt("code", 9),
            ) as String
            val userMessage = invokePrivate(
                connection,
                "safeFailure",
                arrayOf(Throwable::class.java),
                IllegalStateException(nativeMessage),
            ) as String

            assertEquals("ERROR", event.optString("event"))
            assertEquals(expectedNativeMessage, nativeMessage)
            assertEquals(expectedUserMessage, userMessage)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `runner cleanup failure retains leases until a successful disconnect retry`() {
        val fixture = SessionFixture(failRouteCloseCount = 1)
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ -> fixture.session },
        )

        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.FAILED)

            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(0, fixture.tunCloseCount.get())
            assertEquals(
                "Не удалось полностью остановить FPTN или очистить маршруты. Повторите отключение.",
                connection.snapshot().errorMessage,
            )

            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.STOPPED)

            assertEquals(2, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
            assertFalse(Files.exists(fixture.workspace))
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun awaitState(connection: FptnDesktopConnection, expected: DesktopVpnController.State) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val snapshot = connection.snapshot()
            if (snapshot.state == expected && !snapshot.operationPending) return
            TimeUnit.MILLISECONDS.sleep(5)
        }
        throw AssertionError("FPTN did not reach $expected: ${connection.snapshot()}")
    }

    private fun invokePrivate(
        instance: Any,
        name: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any,
    ): Any =
        instance.javaClass.getDeclaredMethod(name, *parameterTypes)
            .apply { isAccessible = true }
            .invoke(instance, *args)

    private class SessionFixture(failRouteCloseCount: Int = 0) {
        val workspace: Path = Files.createTempDirectory("ozero-fptn-startup-outcome")
        val routeCloseCount = AtomicInteger()
        val tunCloseCount = AtomicInteger()
        val session = FptnRunnerSession(
            process = MatrixProcess(),
            eventReader = BufferedReader(StringReader("")),
            controlInput = ByteArrayOutputStream(),
            routeLease = AutoCloseable {
                if (routeCloseCount.incrementAndGet() <= failRouteCloseCount) {
                    error("synthetic route cleanup failure")
                }
            },
            tunLease = AutoCloseable { tunCloseCount.incrementAndGet() },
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
        override fun waitFor(): Int {
            finish()
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            finish()
            return true
        }
        override fun exitValue(): Int {
            check(!alive)
            return 0
        }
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
        fun runnerSeamFailures(): Stream<Arguments> = Stream.of(
            Arguments.of(
                "runner seam exception with authentication error text",
                "FPTN authentication failed",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Проверьте токен и выбранный сервер FPTN.",
            ),
            Arguments.of(
                "runner seam exception with server resolution error text",
                "FPTN server could not be reached",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Не удалось подключиться к серверу FPTN.",
            ),
            Arguments.of(
                "runner seam exception with tunnel startup error text",
                "FPTN tunnel could not start",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Не удалось запустить FPTN туннель.",
            ),
            Arguments.of(
                "runner seam exception with unknown internal detail",
                "internal detail token=private",
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                DesktopVpnController.State.FAILED,
                "Не удалось подключить FPTN. Проверьте настройки и повторите попытку.",
            ),
        )

        @JvmStatic
        fun nativeErrorCodes(): Stream<Arguments> = Stream.of(
            Arguments.of(
                2,
                "FPTN server could not be reached",
                "Не удалось подключиться к серверу FPTN.",
            ),
            Arguments.of(
                3,
                "FPTN authentication failed",
                "Проверьте токен и выбранный сервер FPTN.",
            ),
            Arguments.of(
                5,
                "FPTN tunnel could not start",
                "Не удалось запустить FPTN туннель.",
            ),
            Arguments.of(
                9,
                "FPTN connection failed",
                "Не удалось подключить FPTN. Проверьте настройки и повторите попытку.",
            ),
        )
    }
}
