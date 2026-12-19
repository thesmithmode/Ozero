package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class LinuxHelperSessionBrokerAwaitBoundaryMatrixTest {
    @ParameterizedTest(name = "{0} wraps {1}")
    @MethodSource("awaitFailureCases")
    fun `both broker await paths preserve failure type and context`(
        methodName: String,
        failureKind: FailureKind,
    ) {
        val interruptedBefore = Thread.interrupted()
        val client = LinuxHelperSessionBrokerClient(launchBroker = { error("No broker should launch") })
        val future = CompletableFuture<String>()
        when (failureKind) {
            FailureKind.TIMEOUT -> Unit
            FailureKind.INTERRUPTED -> Thread.currentThread().interrupt()
            FailureKind.BROKER -> future.completeExceptionally(
                LinuxHelperBrokerException("broker rejected request", IllegalStateException("detail")),
            )
            FailureKind.GENERIC -> future.completeExceptionally(IllegalStateException("request failed"))
        }

        try {
            val failure = invokeAwaitFailure(client, methodName, future)
            assertTrue(failure is LinuxHelperBrokerException)
            when (failureKind) {
                FailureKind.TIMEOUT -> {
                    assertEquals("Linux helper request timed out", failure.message)
                    assertTrue(failure.cause is TimeoutException)
                }
                FailureKind.INTERRUPTED -> {
                    assertEquals("Linux helper request was interrupted", failure.message)
                    assertTrue(failure.cause is InterruptedException)
                    assertTrue(Thread.currentThread().isInterrupted)
                }
                FailureKind.BROKER -> {
                    assertEquals("broker rejected request", failure.message)
                    assertEquals("detail", failure.cause?.message)
                }
                FailureKind.GENERIC -> {
                    assertEquals("Linux helper request failed", failure.message)
                    assertEquals("request failed", failure.cause?.message)
                }
            }
        } finally {
            Thread.interrupted()
            if (interruptedBefore) Thread.currentThread().interrupt()
            client.close()
        }
    }

    @ParameterizedTest(name = "{0} returns completed value")
    @MethodSource("awaitMethodNames")
    fun `await paths return a completed value`(methodName: String) {
        val client = LinuxHelperSessionBrokerClient(launchBroker = { error("No broker should launch") })
        val future = CompletableFuture.completedFuture("ready")

        try {
            assertEquals("ready", invokeAwait(client, methodName, future))
        } finally {
            client.close()
        }
    }

    @Test
    fun `execution failure without cause uses the execution wrapper as cause`() {
        val client = LinuxHelperSessionBrokerClient(launchBroker = { error("No broker should launch") })
        val method = LinuxHelperSessionBrokerClient::class.java.getDeclaredMethod(
            "executionFailure",
            String::class.java,
            ExecutionException::class.java,
        ).apply { isAccessible = true }
        val executionFailure = ExecutionException("completion failed", null)

        try {
            val mapped = method.invoke(client, "Linux helper request", executionFailure) as LinuxHelperBrokerException

            assertEquals("Linux helper request failed", mapped.message)
            assertSame(executionFailure, mapped.cause)
        } finally {
            client.close()
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("boundedLineCases")
    fun `bounded broker frame reader accepts only complete lines within byte limit`(testCase: BoundedLineCase) {
        val result = runCatching { readBoundedLine(testCase.bytes, testCase.limit) }

        if (testCase.expectedFailure == null) {
            assertEquals(testCase.expectedLine, result.getOrThrow())
        } else {
            assertTrue(testCase.expectedFailure.isInstance(result.exceptionOrNull()))
        }
    }

    private fun invokeAwaitFailure(
        client: LinuxHelperSessionBrokerClient,
        methodName: String,
        future: CompletableFuture<String>,
    ): Throwable = assertThrows(InvocationTargetException::class.java) {
        invokeAwait(client, methodName, future)
    }.cause ?: error("Reflection wrapper had no cause")

    private fun invokeAwait(
        client: LinuxHelperSessionBrokerClient,
        methodName: String,
        future: CompletableFuture<String>,
    ): String {
        val method = LinuxHelperSessionBrokerClient::class.java.getDeclaredMethod(
            methodName,
            CompletableFuture::class.java,
            Long::class.javaPrimitiveType!!,
            String::class.java,
        ).apply { isAccessible = true }
        val timeout = if (methodName == "await") 1L else TimeUnit.MILLISECONDS.toNanos(2)
        return method.invoke(client, future, timeout, "Linux helper request") as String
    }

    private fun readBoundedLine(bytes: ByteArray, limit: Int): String {
        val companion = LinuxHelperSessionBrokerClient::class.java.declaredClasses
            .single { it.simpleName == "Companion" }
        val method = companion.getDeclaredMethod(
            "readBoundedLine",
            java.io.InputStream::class.java,
            Int::class.javaPrimitiveType!!,
        )
            .apply { isAccessible = true }
        val companionInstance = LinuxHelperSessionBrokerClient::class.java.getDeclaredField("Companion")
            .apply { isAccessible = true }
            .get(null)
        return try {
            method.invoke(companionInstance, ByteArrayInputStream(bytes), limit) as String
        } catch (failure: InvocationTargetException) {
            throw failure.cause ?: failure
        }
    }

    data class BoundedLineCase(
        val name: String,
        val bytes: ByteArray,
        val limit: Int,
        val expectedLine: String? = null,
        val expectedFailure: Class<out Throwable>? = null,
    ) {
        override fun toString(): String = name
    }

    enum class FailureKind {
        TIMEOUT,
        INTERRUPTED,
        BROKER,
        GENERIC,
    }

    private companion object {
        @JvmStatic
        fun awaitMethodNames(): Stream<Arguments> = Stream.of(
            Arguments.of("await"),
            Arguments.of("awaitNanos"),
        )

        @JvmStatic
        fun awaitFailureCases(): Stream<Arguments> = Stream.of("await", "awaitNanos")
            .flatMap { method -> FailureKind.entries.stream().map { kind -> Arguments.of(method, kind) } }

        @JvmStatic
        fun boundedLineCases(): Stream<Arguments> = Stream.of(
            Arguments.of(BoundedLineCase("ordinary line", "frame\n".toByteArray(), 5, "frame")),
            Arguments.of(
                BoundedLineCase(
                    "malformed UTF-8 is rejected",
                    byteArrayOf(0xc3.toByte(), 0x28, 10),
                    2,
                    expectedFailure = LinuxHelperBrokerException::class.java,
                ),
            ),
            Arguments.of(BoundedLineCase("empty line at zero limit", "\n".toByteArray(), 0, "")),
            Arguments.of(BoundedLineCase("exact byte limit", "1234\n".toByteArray(), 4, "1234")),
            Arguments.of(BoundedLineCase("UTF-8 byte limit", "é\n".toByteArray(), 2, "é")),
            Arguments.of(BoundedLineCase("CRLF strips one carriage return", "ok\r\n".toByteArray(), 3, "ok")),
            Arguments.of(
                BoundedLineCase(
                    "excess byte is rejected",
                    "12345\n".toByteArray(),
                    4,
                    expectedFailure = LinuxHelperBrokerException::class.java,
                ),
            ),
            Arguments.of(
                BoundedLineCase(
                    "EOF before newline is rejected",
                    "partial".toByteArray(),
                    7,
                    expectedFailure = EOFException::class.java,
                ),
            ),
            Arguments.of(
                BoundedLineCase(
                    "EOF on empty stream is rejected",
                    byteArrayOf(),
                    7,
                    expectedFailure = EOFException::class.java,
                ),
            ),
        )
    }
}
