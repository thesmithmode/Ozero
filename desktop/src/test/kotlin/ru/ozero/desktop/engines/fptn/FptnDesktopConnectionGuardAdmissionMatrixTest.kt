package ru.ozero.desktop.engines.fptn

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnDesktopConnectionGuardAdmissionMatrixTest {
    @Test
    fun `idle and closed connection guards stay side effect free`() {
        val connection = FptnDesktopConnection()

        assertFalse(connection.cancelConnect())
        assertFalse(connection.markVerified())
        assertNull(connection.activeEgressTarget())
        connection.disconnect()
        assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)

        assertTrue(connection.stopAndClose())
        assertTrue(connection.stopAndClose())
        connection.disconnect()
        assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().operationPending)
    }

    @Test
    fun `a second connection cannot replace an active session`() {
        val workspace = Files.createTempDirectory("ozero-fptn-active-guard")
        val process = GuardProcess()
        val session = FptnRunnerSession(
            process = process,
            eventReader = BufferedReader(StringReader("")),
            controlInput = ByteArrayOutputStream(),
            routeLease = AutoCloseable {},
            tunLease = AutoCloseable {},
            workspace = workspace,
            egressTarget = null,
        )
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ -> session },
        )
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)

        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
                connection.connectAsync(token, server, "example.org").get(1, TimeUnit.SECONDS),
            )
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.markVerified())
            assertFalse(connection.markVerified())
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertFalse(Files.exists(workspace))
    }

    private class GuardProcess : Process() {
        private var alive = true
        private val exit = CompletableFuture<Process>()

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            alive = false
            exit.complete(this)
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waitFor()
            return true
        }
        override fun exitValue(): Int {
            check(!alive)
            return 0
        }
        override fun destroy() {
            alive = false
            exit.complete(this)
        }
        override fun destroyForcibly(): Process = apply { destroy() }
        override fun isAlive(): Boolean = alive
        override fun onExit(): CompletableFuture<Process> = exit
    }
}
