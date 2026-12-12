package ru.ozero.enginebyedpi

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.SocketProtector
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ByeDpiPreflightProtectionCoverageTest {
    @Test
    fun `preflight fails closed when socket protection is denied`() = runTest {
        var attemptedSocket: Socket? = null
        val protector = SocketProtector { socket ->
            attemptedSocket = socket
            false
        }

        val result = ByeDpiPreflight().probe(protector)

        val failure = assertIs<EnginePreflight.Result.Fail>(result)
        assertEquals("VpnService.protect отклонил сокет", failure.reason)
        assertTrue(attemptedSocket?.isClosed == true)
    }

    @Test
    fun `preflight treats protector exception as denied and closes its socket`() = runTest {
        var attemptedSocket: Socket? = null
        val protector = SocketProtector { socket ->
            attemptedSocket = socket
            error("synthetic protect failure")
        }

        val result = ByeDpiPreflight().probe(protector)

        assertIs<EnginePreflight.Result.Fail>(result)
        assertTrue(attemptedSocket?.isClosed == true)
    }
}
