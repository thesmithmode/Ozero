package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan

class FptnDesktopConnectionLifecycleSeamMatrixTest {
    @Test
    fun `active egress lease becomes verified and disconnect releases all resources`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true)
        val connection = connection(fixture)
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectEgressAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertNotNull(connection.activeEgressTarget())
            assertTrue(connection.markVerified())
            assertFalse(connection.markVerified())
            assertEquals(DesktopVpnController.State.VERIFIED, connection.snapshot().state)

            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.STOPPED)

            assertNull(connection.activeEgressTarget())
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
            assertFalse(Files.exists(fixture.workspace))
            assertEquals(listOf(0.toByte()), fixture.controlBytes.toByteArray().toList())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel during runner start closes the returned runner before completing`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = FakeRunnerFixture()
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                fixture.session
            },
        )
        try {
            val attempt = connection.connectAsync(token, server, "example.org")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt.get(3, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().operationPending)
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `disconnect retains failed route cleanup and succeeds on retry`() {
        val fixture = FakeRunnerFixture(failRouteCloseCount = 1)
        val connection = connection(fixture)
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
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `unexpected process exit cleans its resources and records exit reason`() {
        val fixture = FakeRunnerFixture()
        val connection = connection(fixture)
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )

            fixture.process.exit(17)
            awaitState(connection, DesktopVpnController.State.STOPPED)

            assertEquals(
                "Сеанс FPTN завершился неожиданно. Нажмите «Отключить», чтобы очистить маршруты. (code 17)",
                connection.snapshot().errorMessage,
            )
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
            assertFalse(Files.exists(fixture.workspace))
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun connection(fixture: FakeRunnerFixture) = FptnDesktopConnection.forTesting(
        tunInterfaceExists = { true },
        runnerStarter = { _, _, _, _, _ -> fixture.session },
    )

    private fun awaitState(connection: FptnDesktopConnection, expected: DesktopVpnController.State) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val snapshot = connection.snapshot()
            if (snapshot.state == expected && !snapshot.operationPending) return
            TimeUnit.MILLISECONDS.sleep(5)
        }
        throw AssertionError("FPTN did not reach $expected: ${connection.snapshot()}")
    }

    private class FakeRunnerFixture(
        failRouteCloseCount: Int = 0,
        includeEgressTarget: Boolean = false,
    ) {
        val process = FakeProcess()
        val controlBytes = ByteArrayOutputStream()
        val workspace: Path = Files.createTempDirectory("ozero-fptn-lifecycle-test")
        val routeCloseCount = AtomicInteger()
        val tunCloseCount = AtomicInteger()
        val session = FptnRunnerSession(
            process = process,
            eventReader = BufferedReader(StringReader("")),
            controlInput = controlBytes,
            routeLease = AutoCloseable {
                if (routeCloseCount.incrementAndGet() <= failRouteCloseCount) error("synthetic route cleanup failure")
            },
            tunLease = AutoCloseable { tunCloseCount.incrementAndGet() },
            workspace = workspace,
            egressTarget = if (includeEgressTarget) {
                DesktopFptnEgressTarget.create(
                    plan = RoutePlan(
                        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
                        addresses = listOf("10.7.0.2/32"),
                        mtu = 1420,
                        fwmark = null,
                        tunnelRoutes = listOf("0.0.0.0/1"),
                        bypassRoutes = listOf("198.51.100.1/32"),
                        bypassLan = false,
                        externalTunnel = false,
                        dnsServers = listOf("1.1.1.1", "8.8.8.8"),
                    ),
                    processAlive = process::isAlive,
                    exit = process.onExit().thenApply { it.exitValue() },
                    interfaceExists = { true },
                    parentHelperLeaseId = null,
                    isWindows = true,
                )
            } else {
                null
            },
        )
    }

    private class FakeProcess : Process() {
        @Volatile private var alive = true
        private val completion = CompletableFuture<Process>()
        private val stdin = ByteArrayInputStream(ByteArray(0))
        private val stdout = ByteArrayOutputStream()
        private val stderr = ByteArrayInputStream(ByteArray(0))
        private var code = 0

        override fun getOutputStream(): OutputStream = stdout
        override fun getInputStream(): InputStream = stdin
        override fun getErrorStream(): InputStream = stderr
        override fun waitFor(): Int {
            alive = false
            completion.complete(this)
            return code
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            alive = false
            completion.complete(this)
            return true
        }
        override fun exitValue(): Int {
            check(!alive) { "process is still running" }
            return code
        }
        override fun destroy() {
            alive = false
            completion.complete(this)
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun isAlive(): Boolean = alive
        override fun onExit(): CompletableFuture<Process> = completion

        fun exit(exitCode: Int) {
            code = exitCode
            alive = false
            completion.complete(this)
        }
    }

    private companion object {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
    }
}
