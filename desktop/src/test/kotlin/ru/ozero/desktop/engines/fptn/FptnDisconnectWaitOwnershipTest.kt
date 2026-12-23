package ru.ozero.desktop.engines.fptn

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnDisconnectWaitOwnershipTest {
    @Test
    fun `interrupted waiter leaves queued cleanup owned until it finishes`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val workspace = Files.createTempDirectory("fptn-wait-")
        val session = FptnRunnerSession(
            process = TestProcess(),
            eventReader = BufferedReader(StringReader("")),
            controlInput = ByteArrayOutputStream(),
            routeLease = AutoCloseable {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                closes.incrementAndGet()
            },
            tunLease = AutoCloseable { closes.incrementAndGet() },
            workspace = workspace,
            egressTarget = null,
        )
        val connection = FptnDesktopConnection.forTesting { _, _, _, _, _ -> session }
        try {
            connect(connection)
            val waiting = CompletableFuture.supplyAsync {
                Thread.currentThread().interrupt()
                try {
                    connection.disconnectAndWait() to Thread.currentThread().isInterrupted
                } finally {
                    Thread.interrupted()
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(false to true, waiting.get(5, TimeUnit.SECONDS))
            assertTrue(connection.snapshot().operationPending)
            assertTrue(Files.exists(workspace))
            release.countDown()
            assertTrue(connection.disconnectAndWait())
            assertEquals(2, closes.get())
            assertFalse(Files.exists(workspace))
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
            Files.deleteIfExists(workspace)
        }
    }

    @Test
    fun `wait after failed route cleanup reports failure and a second wait retries`() {
        val routeAttempts = AtomicInteger()
        val tunAttempts = AtomicInteger()
        val workspace = Files.createTempDirectory("fptn-wait-retry-")
        val session = FptnRunnerSession(
            process = TestProcess(),
            eventReader = BufferedReader(StringReader("")),
            controlInput = ByteArrayOutputStream(),
            routeLease = AutoCloseable {
                if (routeAttempts.incrementAndGet() == 1) error("route busy")
            },
            tunLease = AutoCloseable { tunAttempts.incrementAndGet() },
            workspace = workspace,
            egressTarget = null,
        )
        val connection = FptnDesktopConnection.forTesting { _, _, _, _, _ -> session }
        try {
            connect(connection)
            assertFalse(connection.disconnectAndWait())
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertEquals(1, routeAttempts.get())
            assertEquals(0, tunAttempts.get())
            assertTrue(Files.exists(workspace))
            assertTrue(connection.disconnectAndWait())
            assertEquals(2, routeAttempts.get())
            assertEquals(1, tunAttempts.get())
            assertFalse(Files.exists(workspace))
            assertTrue(connection.disconnectAndWait())
            assertEquals(2, routeAttempts.get())
        } finally {
            assertTrue(connection.stopAndClose())
            Files.deleteIfExists(workspace)
        }
    }

    private fun connect(connection: FptnDesktopConnection) {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "example.test", 443, "fingerprint", null)
        assertEquals(
            FptnDesktopConnection.StartAttemptResult.ACTIVE,
            connection.connectAsync(token, server, "example.test").get(5, TimeUnit.SECONDS),
        )
    }

    private class TestProcess : Process() {
        private val exit = CompletableFuture<Process>()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun isAlive() = !exit.isDone
        override fun onExit(): CompletableFuture<Process> = exit
        override fun waitFor(): Int {
            exit.complete(this)
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waitFor()
            return true
        }
        override fun exitValue(): Int {
            check(!isAlive())
            return 0
        }
        override fun destroy() {
            exit.complete(this)
        }
    }
}
