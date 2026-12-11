package ru.ozero.enginebyedpi

import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.SocketProtector
import kotlin.test.assertIs

class ByeDpiPreflightSocketProtectionMatrixTest {
    @Test
    fun `protector rejection and protector exceptions fail closed and close the socket`() = runBlocking {
        val cases: List<(Socket) -> Boolean> = listOf(
            { false },
            { throw IllegalStateException("synthetic protector failure") },
            { throw SecurityException("synthetic permission denial") },
        )

        cases.forEach { protect ->
            val calls = AtomicInteger()
            val socket = AtomicReference<Socket>()
            val result = ByeDpiPreflight().probe(
                SocketProtector { candidate ->
                    calls.incrementAndGet()
                    socket.set(candidate)
                    protect(candidate)
                },
            )

            val failure = assertIs<EnginePreflight.Result.Fail>(result)
            assertEquals("VpnService.protect отклонил сокет", failure.reason)
            assertEquals(1, calls.get())
            assertTrue(requireNotNull(socket.get()).isClosed)
        }
    }

    @Test
    fun `protected but already closed socket reports connection failure without network access`() = runBlocking {
        val calls = AtomicInteger()
        val socket = AtomicReference<Socket>()
        val result = ByeDpiPreflight().probe(
            SocketProtector { candidate ->
                calls.incrementAndGet()
                socket.set(candidate)
                candidate.close()
                true
            },
        )

        val failure = assertIs<EnginePreflight.Result.Fail>(result)
        assertTrue(failure.reason.startsWith("connect ${ByeDpiPreflight.HOST}:${ByeDpiPreflight.PORT}"))
        assertTrue(failure.reason.contains("SocketException"))
        assertEquals(1, calls.get())
        assertTrue(requireNotNull(socket.get()).isClosed)
    }
}
