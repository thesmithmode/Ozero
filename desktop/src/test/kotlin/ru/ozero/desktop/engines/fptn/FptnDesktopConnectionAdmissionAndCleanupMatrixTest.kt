package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

/** Public lifecycle edge cases exercised with injected sessions; no native runner or network is used. */
class FptnDesktopConnectionAdmissionAndCleanupMatrixTest {
    @Test
    fun `interrupted disconnect wait preserves cleanup for a later waiter`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = AtomicReference<Pair<Boolean, Boolean>>()
        val fixture = SessionFixture()
        val session = fixture.session.copy(
            routeLease = AutoCloseable {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                fixture.session.routeLease.close()
            },
        )
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ -> session },
        )
        val waiter = Thread {
            val stopped = connection.disconnectAndWait()
            result.set(stopped to Thread.currentThread().isInterrupted)
        }
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            waiter.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            waiter.interrupt()
            waiter.join(5_000)
            assertFalse(waiter.isAlive)
            assertEquals(false to true, result.get())
            assertEquals(0, fixture.tunCloseCount.get())
            release.countDown()
            assertTrue(connection.disconnectAndWait())
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
        } finally {
            release.countDown()
            waiter.join(5_000)
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `sync invalid SNI throws while async invalid SNI completes without entering lifecycle`() {
        val connection = FptnDesktopConnection()
        try {
            assertThrows(IllegalArgumentException::class.java) {
                connection.connect(token, server, "invalid!sni")
            }
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                connection.connectAsync(token, server, "invalid!sni").get(1, TimeUnit.SECONDS),
            )
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `connect admission reports not started during active attempt and after close`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = SessionFixture()
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                session.session
            },
        )
        try {
            val first = connection.connectAsync(token, server, "example.org")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
                connection.connectEgressAsync(token, server, "example.org").get(1, TimeUnit.SECONDS),
            )
            assertTrue(connection.cancelConnect())
            release.countDown()
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, first.get(2, TimeUnit.SECONDS))
            assertTrue(connection.stopAndClose())
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
                connection.connectAsync(token, server, "example.org").get(1, TimeUnit.SECONDS),
            )
            assertTrue(connection.stopAndClose())
        } finally {
            release.countDown()
            connection.stopAndClose()
        }
    }

    @Test
    fun `cancelled startup exception is cancelled when no cleanup lease remains`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connection = FptnDesktopConnection.forTesting(runnerStarter = { _, _, _, _, _ ->
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            throw IllegalStateException("startup interrupted")
        })
        try {
            val attempt = connection.connectAsync(token, server, "example.org")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt.get(2, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertNull(connection.snapshot().errorMessage)
            assertNull(connection.snapshot().diagnosticFailure)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancelled returned runner with cleanup failure retains failed state and can retry`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = SessionFixture(failRouteCloseCount = 1)
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                session.session
            },
        )
        try {
            val attempt = connection.connectAsync(token, server, "example.org")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED,
                attempt.get(2, TimeUnit.SECONDS),
            )
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertEquals(1, session.routeCloseCount.get())
            assertEquals(0, session.tunCloseCount.get())

            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.STOPPED)
            assertEquals(2, session.routeCloseCount.get())
            assertEquals(1, session.tunCloseCount.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `stop and close failure reopens connection for cleanup retry`() {
        val session = SessionFixture(failRouteCloseCount = 1)
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ -> session.session },
        )
        assertEquals(
            FptnDesktopConnection.StartAttemptResult.ACTIVE,
            connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
        )

        assertFalse(connection.stopAndClose())
        assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
        assertEquals(1, session.routeCloseCount.get())
        assertEquals(0, session.tunCloseCount.get())
        assertTrue(connection.stopAndClose())
        assertEquals(2, session.routeCloseCount.get())
        assertEquals(1, session.tunCloseCount.get())
        assertTrue(connection.stopAndClose())
    }

    @Test
    fun `unexpected exit cleanup failure is exposed and explicit disconnect retries it`() {
        val session = SessionFixture(failRouteCloseCount = 1)
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ -> session.session },
        )
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            session.process.exit(21)
            awaitState(connection, DesktopVpnController.State.FAILED)
            assertEquals(
                "Не удалось полностью остановить FPTN или очистить маршруты. Повторите отключение.",
                connection.snapshot().errorMessage,
            )
            assertEquals(1, session.routeCloseCount.get())

            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.STOPPED)
            assertEquals(2, session.routeCloseCount.get())
            assertEquals(1, session.tunCloseCount.get())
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

    private class SessionFixture(failRouteCloseCount: Int = 0) {
        val routeCloseCount = AtomicInteger()
        val tunCloseCount = AtomicInteger()
        private val workspace: Path = Files.createTempDirectory("ozero-fptn-admission-test")
        val process = MatrixProcess()
        private val control = ByteArrayOutputStream()
        val session = FptnRunnerSession(
            process = process,
            eventReader = java.io.BufferedReader(java.io.StringReader("")),
            controlInput = control,
            routeLease = AutoCloseable {
                if (routeCloseCount.incrementAndGet() <= failRouteCloseCount) error("route cleanup failed")
            },
            tunLease = AutoCloseable { tunCloseCount.incrementAndGet() },
            workspace = workspace,
            egressTarget = null,
        )
    }

    private class MatrixProcess : Process() {
        @Volatile private var alive = true
        private val completed = CompletableFuture<Process>()
        private var code = 0
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            finish(0)
            return code
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            finish(0)
            return true
        }
        override fun exitValue(): Int {
            check(!alive)
            return code
        }
        override fun destroy() {
            finish(0)
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun isAlive(): Boolean = alive
        override fun onExit(): CompletableFuture<Process> = completed
        fun exit(exitCode: Int) = finish(exitCode)
        private fun finish(exitCode: Int) {
            code = exitCode
            alive = false
            completed.complete(this)
        }
    }

    private companion object {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
    }
}
