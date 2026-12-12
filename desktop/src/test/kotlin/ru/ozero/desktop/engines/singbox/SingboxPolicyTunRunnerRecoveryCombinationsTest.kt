package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunRunnerRecoveryCombinationsTest {
    @ParameterizedTest(name = "exit={0}, fail once at {1}")
    @MethodSource("shutdownCases")
    fun `protected leases survive runtime exit and cleanup resumes in dependency order`(
        exit: String,
        failures: List<String>,
    ) {
        val fixture = Fixture(failures)
        val runner = fixture.runner
        assertEquals(SingboxPolicyTunRunner.State.Active, fixture.start())
        assertEquals(listOf("device", "process", "routes"), fixture.acquired)
        if (exit != "none") {
            val signal = fixture.signals.getValue(exit)
            if (exit == "process") signal.complete(23) else signal.completeExceptionally(IOException(exit))
            val state = runner.state() as SingboxPolicyTunRunner.State.Failed
            assertTrue(state.message.contains(if (exit == "process") "sing-box exited" else "engine target exited"))
            assertTrue(runner.hasPendingCleanup())
            assertSame(state, fixture.start())
        }
        assertTrue(fixture.released.isEmpty())

        failures.forEach { resource ->
            val state = runner.stop() as SingboxPolicyTunRunner.State.Failed
            assertSame(fixture.errors.getValue(resource), state.failure)
            assertEquals(resource, fixture.attempts.last())
            assertEquals(releaseOrder.takeWhile { it != resource }, fixture.released)
            assertTrue(runner.hasPendingCleanup())
            assertSame(state, fixture.start())
        }
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertFalse(runner.hasPendingCleanup())
        assertEquals(releaseOrder, fixture.released)
        assertEquals(failures.size + 1, fixture.attempts.count { it == "process" })
        releaseOrder.drop(1).forEach { resource ->
            assertEquals(if (resource in failures) 2 else 1, fixture.attempts.count { it == resource })
        }

        runner.close()
        fixture.signals.values.forEach { it.complete(1) }
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.state())
        assertEquals(releaseOrder + "runtime", fixture.released)
        assertThrows(IllegalStateException::class.java) { fixture.start() }
    }

    @ParameterizedTest(name = "start={0}, rollback={1}")
    @MethodSource("startupCases")
    fun `startup failure preserves its source when rollback stalls before route publication`(
        phase: String,
        rollback: String,
    ) {
        val fixture = Fixture(listOf(rollback), phase)
        val failed = fixture.start() as SingboxPolicyTunRunner.State.Failed
        val primary = requireNotNull(failed.failure)
        when (phase) {
            "launch", "routes" -> assertSame(fixture.startError, primary)
            "rejected" -> assertSame(fixture.startError, primary.cause)
            "not-ready" -> assertTrue(primary.message.orEmpty().contains("interface did not become ready"))
            "early-exit" -> assertTrue(primary.message.orEmpty().contains("engine target exited"))
        }
        assertSame(fixture.errors.getValue(rollback), primary.suppressed.single())
        assertTrue(fixture.runner.hasPendingCleanup())
        assertEquals(rollback, fixture.attempts.last())
        assertEquals(releaseOrder.filterNot { it == "routes" }.takeWhile { it != rollback }, fixture.released)
        assertSame(failed, fixture.start())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, fixture.runner.stop())
        assertFalse(fixture.runner.hasPendingCleanup())
        assertEquals(releaseOrder - "routes", fixture.released)
        assertEquals(if (phase == "routes") 1 else 0, fixture.acquired.count { it == "routes" })
    }

    private class Fixture(failures: List<String>, private val phase: String = "") {
        val acquired = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val released = mutableListOf<String>()
        val errors = failures.associateWith { IOException(it) }
        val startError = IOException("startup")
        val signals = listOf("process", "masque", "opera").associateWith { CompletableFuture<Int>() }

        private fun release(resource: String) {
            val first = resource !in attempts
            attempts += resource
            if (first) errors[resource]?.let { throw it }
            if (resource !in released || resource != "process") released += resource
        }

        private val process = object : PolicyTunProcess {
            private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                acquired += "process"
                if (phase == "launch") throw startError
                if (phase == "early-exit") signals.getValue("opera").complete(2)
                current = if (phase == "rejected") {
                    PolicyTunProcess.State.Failed("rejected", startError)
                } else {
                    PolicyTunProcess.State.Running(42)
                }
                return current
            }

            override fun state() = current
            override fun exitSignal() = signals.getValue("process")

            override fun stop(): PolicyTunProcess.State {
                release("process")
                current = PolicyTunProcess.State.Stopped
                return current
            }
        }

        private fun target(id: String, port: Int): PolicyTunTarget {
            val delegate = DesktopPolicyRuntimeTestTarget(id, port, mutableListOf())
            return object : PolicyTunTarget by delegate {
                override fun exitSignal() = signals.getValue(id)
                override fun isExited() = exitSignal().isDone
                override fun close() = release(id)
            }
        }

        private val targets = listOf(target("masque", 24001), target("opera", 24002))
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                acquired += "device"
                AutoCloseable { release("device") }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                acquired += "routes"
                if (phase == "routes") throw startError
                AutoCloseable { release("routes") }
            },
            privateDataDirectory = Path.of("unused"),
            interfaceProbe = PolicyTunInterfaceProbe { phase != "not-ready" },
            startupTimeoutMillis = 0,
            runtimeOwner = AutoCloseable { release("runtime") },
        )

        fun start() = runner.start(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), targets)
    }

    companion object {
        private val releaseOrder = listOf("process", "routes", "device", "opera", "masque")

        @JvmStatic
        fun shutdownCases() = listOf("none", "process", "opera", "masque").flatMap { exit ->
            (0 until (1 shl releaseOrder.size)).map { mask ->
                Arguments.of(exit, releaseOrder.filterIndexed { index, _ -> mask and (1 shl index) != 0 })
            }
        }

        @JvmStatic
        fun startupCases() = listOf("launch", "routes", "rejected", "not-ready", "early-exit").flatMap { phase ->
            (releaseOrder - "routes").map { stage -> Arguments.of(phase, stage) }
        }
    }
}
