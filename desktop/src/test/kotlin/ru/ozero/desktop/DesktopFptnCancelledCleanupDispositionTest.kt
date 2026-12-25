package ru.ozero.desktop

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.engines.fptn.FptnRunnerSession
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopFptnCancelledCleanupDispositionTest : MainDesktopActionFixture() {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val routeCloses = AtomicInteger()
    private val tunCloses = AtomicInteger()
    private var failRouteClose = false

    override fun createFptnConnection() = FptnDesktopConnection.forTesting(
        tunInterfaceExists = { true },
        runnerStarter = { _, _, _, _, mode ->
            check(mode == FptnDesktopConnection.RoutingMode.EGRESS_ONLY)
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            val process = StoppingProcess()
            FptnRunnerSession(
                process = process,
                eventReader = "".reader().buffered(),
                controlInput = process.outputStream,
                routeLease = AutoCloseable {
                    if (routeCloses.incrementAndGet() == 1 && failRouteClose) throw IOException("route busy")
                },
                tunLease = AutoCloseable { tunCloses.incrementAndGet() },
                workspace = Files.createTempDirectory(home, "fptn-cancel"),
                egressTarget = null,
            )
        },
    )

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `cancelled startup reports whether route cleanup was retained`(retainRoute: Boolean) {
        failRouteClose = retainRoute
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
        with(desktop) {
            fptnToken = FptnDesktopToken(1, "user", "password", listOf(server))
            selectedFptnServer = server
            fptnSni = "example.org"
        }
        val attempt = desktop.startDesktopEngineAttempt("FPTN", false)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(desktop.cancelEngineStart("FPTN"))
        } finally {
            release.countDown()
        }
        val outcome = attempt.get(5, TimeUnit.SECONDS)
        assertNull(desktop.policyRuntime.currentPolicySession)
        assertEquals(1, routeCloses.get())
        if (retainRoute) {
            assertEquals(
                DesktopEngineStartOutcome.Failed(
                    false,
                    "Не удалось полностью остановить FPTN или очистить маршруты. Повторите отключение.",
                ),
                outcome,
            )
            assertEquals(State.FAILED, desktop.fptnConnection.snapshot().state)
            assertEquals(0, tunCloses.get())
            assertTrue(desktop.fptnConnection.stopAndClose())
            assertEquals(2, routeCloses.get())
        } else {
            assertEquals(DesktopEngineStartOutcome.Cancelled, outcome)
            assertEquals(State.STOPPED, desktop.fptnConnection.snapshot().state)
        }
        assertEquals(1, tunCloses.get())
        assertFalse(desktop.cancelEngineStart("FPTN"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a missing egress target is cleaned or retained for retry`(retainRoute: Boolean) {
        failRouteClose = retainRoute
        release.countDown()
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
        with(desktop) {
            fptnToken = FptnDesktopToken(1, "user", "password", listOf(server))
            selectedFptnServer = server
            fptnSni = "example.org"
        }
        assertEquals(
            DesktopEngineStartOutcome.Failed(!retainRoute, "FPTN egress target is not ready."),
            desktop.startDesktopEngineAttempt("FPTN", false).get(5, TimeUnit.SECONDS),
        )
        assertEquals(if (retainRoute) State.FAILED else State.STOPPED, desktop.fptnConnection.snapshot().state)
        assertNull(desktop.policyRuntime.currentPolicySession)
        assertEquals(1, routeCloses.get())
        assertEquals(if (retainRoute) 0 else 1, tunCloses.get())
        assertTrue(desktop.fptnConnection.stopAndClose())
        assertEquals(State.STOPPED, desktop.fptnConnection.snapshot().state)
        assertEquals(if (retainRoute) 2 else 1, routeCloses.get())
        assertEquals(1, tunCloses.get())
    }

    private class StoppingProcess : Process() {
        private val control = ByteArrayOutputStream()
        private var alive = true
        override fun getOutputStream() = control

        override fun getInputStream(): InputStream = InputStream.nullInputStream()

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun isAlive() = alive

        override fun onExit(): CompletableFuture<Process> = CompletableFuture()

        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0

        override fun destroy() {
            alive = false
        }

        override fun waitFor(): Int {
            destroy()
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            destroy()
            return true
        }
    }
}
