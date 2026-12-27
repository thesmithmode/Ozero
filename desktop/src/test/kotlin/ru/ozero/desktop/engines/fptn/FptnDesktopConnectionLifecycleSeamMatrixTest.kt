package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.BufferedReader
import java.io.IOException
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
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperDependency
import ru.ozero.desktop.vpn.routing.RoutePlan

class FptnDesktopConnectionLifecycleSeamMatrixTest {
    @Test
    fun `egress handoff waits for cleanup and reports a retained lease`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true, failRouteCloseCount = 1)
        val connection = connection(fixture)
        try {
            val cleaned = connection.connectEgressAsync(token, server, "example.org")
                .thenComposeAsync { result ->
                    assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
                    CompletableFuture.completedFuture(connection.disconnectAndWait())
                }
            assertFalse(cleaned.get(3, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertEquals(0, fixture.tunCloseCount.get())

            assertTrue(connection.disconnectAndWait())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertEquals(2, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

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
    fun `disconnect during runner start queues cleanup before reporting completion`() {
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
            connection.disconnect()
            assertTrue(connection.snapshot().operationPending)
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            release.countDown()
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt.get(3, TimeUnit.SECONDS))
            assertTrue(connection.disconnectAndWait())
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `close during runner start cancels and waits for owned cleanup`() {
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
            val closing = CompletableFuture.supplyAsync { connection.stopAndClose() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (connection.snapshot().state != DesktopVpnController.State.STOPPING) {
                check(System.nanoTime() < deadline) { "FPTN close did not request cancellation" }
                Thread.sleep(5)
            }
            assertFalse(closing.isDone)
            release.countDown()
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt.get(3, TimeUnit.SECONDS))
            assertTrue(closing.get(3, TimeUnit.SECONDS))
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        } finally {
            release.countDown()
            connection.stopAndClose()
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
    fun `retry after TUN cleanup failure does not release routes twice`() {
        val fixture = FakeRunnerFixture(failTunCloseCount = 1)
        val connection = connection(fixture)
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.FAILED)
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.STOPPED)
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(2, fixture.tunCloseCount.get())
            assertFalse(Files.exists(fixture.workspace))
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `child exiting during stop still releases the route and tunnel`() {
        val fixture = FakeRunnerFixture(exitDuringControlWrite = true)
        val connection = connection(fixture)
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            connection.disconnect()
            awaitState(connection, DesktopVpnController.State.STOPPED)
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
            assertFalse(Files.exists(fixture.workspace))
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

    @Test
    fun `restart after unexpected exit owns a fresh runner and leases`() {
        val first = FakeRunnerFixture()
        val second = FakeRunnerFixture()
        val starts = AtomicInteger()
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ ->
                when (starts.getAndIncrement()) {
                    0 -> first.session
                    1 -> second.session
                    else -> error("unexpected FPTN start")
                }
            },
        )
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            first.process.exit(17)
            awaitState(connection, DesktopVpnController.State.STOPPED)
            assertEquals(1, first.routeCloseCount.get())
            assertEquals(1, first.tunCloseCount.get())
            assertFalse(Files.exists(first.workspace))

            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(2, TimeUnit.SECONDS),
            )
            assertEquals(2, starts.get())
            assertTrue(second.process.isAlive)
            assertEquals(0, second.routeCloseCount.get())
            assertEquals(0, second.tunCloseCount.get())
            assertTrue(connection.disconnectAndWait())
            assertEquals(1, first.routeCloseCount.get())
            assertEquals(1, first.tunCloseCount.get())
            assertEquals(1, second.routeCloseCount.get())
            assertEquals(1, second.tunCloseCount.get())
            assertFalse(Files.exists(second.workspace))
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `egress remains hidden until the process observer is installed and vanishes on interface loss`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true)
        val connection = connection(fixture)
        val watching = CountDownLatch(1)
        val resume = CountDownLatch(1)
        fixture.process.onObservation = {
            watching.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }
        try {
            val attempt = connection.connectEgressAsync(token, server, "example.org")
            assertTrue(watching.await(3, TimeUnit.SECONDS))
            assertTrue(connection.snapshot().operationPending)
            assertFalse(connection.markVerified())
            assertNull(connection.activeEgressTarget())
            resume.countDown()
            assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, attempt.get(3, TimeUnit.SECONDS))
            assertTrue(connection.markVerified())
            assertNotNull(connection.activeEgressTarget())
            fixture.linkPresent = false
            assertNull(connection.activeEgressTarget())
        } finally {
            resume.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `egress cannot be verified after its interface disappears`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true)
        val connection = connection(fixture)
        try {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectEgressAsync(token, server, "example.org").get(3, TimeUnit.SECONDS),
            )
            fixture.linkPresent = false
            assertFalse(connection.markVerified())
            assertNull(connection.activeEgressTarget())
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `egress exit observation retains the parent until the policy owner stops it`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true)
        connection(fixture).use { connection ->
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectEgressAsync(token, server, "example.org").get(3, TimeUnit.SECONDS),
            )
            Files.delete(fixture.workspace)
            fixture.process.onExit().completeExceptionally(IOException("private runner details"))
            awaitState(connection, DesktopVpnController.State.FAILED)
            val message = requireNotNull(connection.snapshot().errorMessage)
            assertTrue(message.contains("exit status unavailable"))
            assertFalse(message.contains("private runner details"))
            assertNull(connection.activeEgressTarget())
            assertEquals(0, fixture.routeCloseCount.get())
            assertEquals(0, fixture.tunCloseCount.get())
            assertTrue(connection.disconnectAndWait())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
        }
    }

    @Test
    fun `packet channel failure notifies egress owner and retains resources until disconnect`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true)
        val failure = CompletableFuture<Throwable>()
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, _, _, _, _ -> fixture.session.copy(packetFailure = failure) },
        )
        connection.use {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectEgressAsync(token, server, "example.org").get(3, TimeUnit.SECONDS),
            )
            val target = requireNotNull(connection.activeEgressTarget())
            failure.complete(IOException("private runner details"))
            awaitState(connection, DesktopVpnController.State.FAILED)
            runCatching { target.exit.get(2, TimeUnit.SECONDS) }
            assertTrue(target.exit.isCompletedExceptionally)
            assertEquals("FPTN packet channel disconnected", connection.snapshot().errorMessage)
            assertNull(connection.activeEgressTarget())
            assertTrue(fixture.process.isAlive)
            assertEquals(0, fixture.routeCloseCount.get())
            assertEquals(0, fixture.tunCloseCount.get())
            assertTrue(connection.disconnectAndWait())
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `egress interface loss signals policy failure without competing for parent cleanup`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true)
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { fixture.linkPresent },
            runnerStarter = { _, _, _, _, _ -> fixture.session },
        )
        connection.use {
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.ACTIVE,
                connection.connectEgressAsync(token, server, "example.org").get(3, TimeUnit.SECONDS),
            )
            val target = requireNotNull(connection.activeEgressTarget())
            fixture.linkPresent = false
            awaitState(connection, DesktopVpnController.State.FAILED)
            runCatching { target.exit.get(2, TimeUnit.SECONDS) }
            assertTrue(target.exit.isCompletedExceptionally)
            assertEquals(0, fixture.routeCloseCount.get())
            assertEquals(0, fixture.tunCloseCount.get())
            assertTrue(connection.disconnectAndWait())
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
        }
    }

    @Test
    fun `synchronous connect reports the dependency hint and clears it after a cancelled retry`() {
        val cause = LinuxHelperBrokerException("internal detail", missingDependency = LinuxHelperDependency.IPROUTE2)
        var attempt = 0
        lateinit var connection: FptnDesktopConnection
        connection = FptnDesktopConnection.forTesting { _, _, _, _, _ ->
            if (++attempt == 1) throw IOException("private server", cause)
            check(connection.cancelConnect())
            throw IOException("cancelled")
        }
        connection.use {
            it.connect(token, server, "example.org")
            awaitState(it, DesktopVpnController.State.FAILED)
            assertEquals(LinuxHelperDependency.IPROUTE2.installHint, it.snapshot().errorMessage)
            it.disconnect()
            awaitState(it, DesktopVpnController.State.STOPPED)
            it.connect(token, server, "example.org")
            awaitState(it, DesktopVpnController.State.STOPPED)
            assertEquals(2, attempt)
            assertNull(it.snapshot().errorMessage)
            assertNull(it.snapshot().diagnosticFailure)
        }
    }

    @Test
    fun `Auto retries a clean endpoint failure then owns only the working server`() {
        val fixture = FakeRunnerFixture(includeEgressTarget = true)
        val candidates = List(7) { index -> server.copy(name = "Candidate $index", port = 443 + index) }
        val working = candidates.last()
        val visited = mutableListOf<FptnDesktopServer>()
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            runnerStarter = { _, selected, _, _, _ ->
                visited += selected
                if (selected != working) throw FptnRetryableEndpointFailure("FPTN server could not be reached")
                fixture.session
            },
        )
        try {
            val result = connection.connectEgressAsync(token, candidates, "example.org", automatic = true)
                .get(3, TimeUnit.SECONDS)
            assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
            assertEquals(candidates, visited)
            assertNotNull(connection.activeEgressTarget())
            assertTrue(connection.disconnectAndWait())
            assertEquals(1, fixture.routeCloseCount.get())
            assertEquals(1, fixture.tunCloseCount.get())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `Auto stops retrying when cancelled during a candidate`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val connection = FptnDesktopConnection.forTesting(
            runnerStarter = { _, _, _, _, _ ->
                attempts.incrementAndGet()
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                throw FptnRetryableEndpointFailure("FPTN server could not be reached")
            },
        )
        try {
            val result = connection.connectEgressAsync(
                token, listOf(server, server.copy(port = 8443)), "example.org", automatic = true,
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, result.get(3, TimeUnit.SECONDS))
            assertEquals(1, attempts.get())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        } finally {
            release.countDown()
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
        failTunCloseCount: Int = 0,
        includeEgressTarget: Boolean = false,
        exitDuringControlWrite: Boolean = false,
    ) {
        @Volatile var linkPresent = true
        val process = FakeProcess()
        val controlBytes = ByteArrayOutputStream()
        val workspace: Path = Files.createTempDirectory("ozero-fptn-lifecycle-test")
        val routeCloseCount = AtomicInteger()
        val tunCloseCount = AtomicInteger()
        val session = FptnRunnerSession(
            process = process,
            eventReader = BufferedReader(StringReader("")),
            controlInput = if (exitDuringControlWrite) {
                object : OutputStream() {
                    override fun write(value: Int) {
                        process.exit(0)
                        throw IOException("Child closed stdin")
                    }
                }
            } else {
                controlBytes
            },
            routeLease = AutoCloseable {
                if (routeCloseCount.incrementAndGet() <= failRouteCloseCount) error("synthetic route cleanup failure")
            },
            tunLease = AutoCloseable {
                if (tunCloseCount.incrementAndGet() <= failTunCloseCount) error("synthetic TUN cleanup failure")
            },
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
                    interfaceExists = { linkPresent },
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
        var onObservation: () -> Unit = {}
        override fun onExit(): CompletableFuture<Process> = completion.also { onObservation() }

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
