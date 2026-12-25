package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.stream.Stream
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

class LinuxByeDpiProcessLifecycleMatrixTest {
    @TempDir
    lateinit var temp: Path

    @ParameterizedTest(name = "{0}")
    @MethodSource("readinessCases")
    @EnabledOnOs(OS.LINUX)
    fun `launcher enforces helper readiness and releases rejected leases`(value: Any) {
        val case = value as ReadinessCase
        val fixture = fixture(case.ready, case.alive, case.exited, case.stopFailure)

        if (case.failureMessage == null) {
            val process = fixture.launcher.start(fixture.executable, 10_801, listOf("-s5", "value with spaces"))

            assertEquals(42_424L, process.pid)
            assertTrue(process.isAlive())
            assertEquals(1, fixture.helper.startCount)
            assertEquals(120_000L, fixture.helper.startTimeout)
            assertEquals(10_801, fixture.helper.payload?.getInt("listenPort"))
            assertEquals(
                listOf("-s5", "value with spaces"),
                fixture.helper.payload?.getJSONArray("arguments")?.let { array ->
                    (0 until array.length()).map(array::getString)
                },
            )
            assertEquals(0, fixture.helper.stopTimeouts.size)
        } else {
            val failure = assertThrows(IOException::class.java) {
                fixture.launcher.start(fixture.executable, 10_801, emptyList())
            }

            assertEquals(1, fixture.helper.stopTimeouts.size)
            assertEquals(120_000L, fixture.helper.stopTimeouts.single())
            if (case.stopFailure) {
                val pending = failure as ByeDpiLaunchException
                assertEquals(case.failureMessage, pending.cause?.message)
                assertEquals(1, pending.cause?.suppressed?.size)
                assertFalse(pending.pendingProcess is ByeDpiManagedProcess)
                fixture.helper.stopFailure = false
                assertTrue(pending.pendingProcess.terminate(5))
                assertEquals(listOf(120_000L, 120_000L), fixture.helper.stopTimeouts)
                assertEquals(listOf(fixture.helper.requestedLeaseId), fixture.helper.pendingStops)
            } else {
                assertEquals(case.failureMessage, failure.message)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `startup without READY and failed broker cleanup retains exact owner and blocks another start`() {
        val fixture = fixture(LinuxHelperReady("READY 42424", 42_424), alive = true, stopFailure = true)
        fixture.helper.startFailure = IOException("start timed out")
        fixture.helper.reportPendingStart = true
        assertTrue(fixture.executable.toFile().setExecutable(true))
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = fixture.executable,
            processLauncher = fixture.launcher,
            availabilityProvider = { ByeDpiDesktopCapabilities(true, true, true, "ready") },
            portAllocator = { 24_321 },
            readinessProbe = { error("No ready process") },
        )
        val first = assertThrows(IllegalStateException::class.java) {
            engine.start("""{"socksPort":0}""")
        }
        val carrier = first.cause as ByeDpiLaunchException
        assertFalse(carrier.pendingProcess is ByeDpiManagedProcess)
        assertEquals("start timed out", carrier.cause?.message)
        assertTrue(engine.state() is ByeDpiDesktopEngine.State.Failed)
        assertThrows(IOException::class.java) { engine.stop() }
        assertTrue(engine.state() is ByeDpiDesktopEngine.State.Failed)
        assertThrows(IOException::class.java) { engine.start("""{"socksPort":0}""") }
        assertEquals(1, fixture.helper.startCount)
        fixture.helper.stopFailure = false
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
        assertEquals(List(3) { fixture.helper.requestedLeaseId }, fixture.helper.pendingStops)
        assertEquals(1, fixture.helper.startCount)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `managed process reports exit state drains harmlessly and stops through broker lease`() {
        val fixture = fixture(LinuxHelperReady("READY 42424", 42_424), alive = true)
        val process = fixture.launcher.start(fixture.executable, 11_000, emptyList())

        assertTrue(process.isAlive())
        process.drainOutputWithoutLogging()
        assertTrue(process.terminate(5))
        assertEquals(listOf(120_000L), fixture.helper.stopTimeouts)
        assertFalse(process.isAlive())
        assertTrue(process.exitSignal.isDone)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `managed process promotes stop timeout and wraps helper stop failure`() {
        val fixture = fixture(LinuxHelperReady("READY 42424", 42_424), alive = true)
        val process = fixture.launcher.start(fixture.executable, 11_001, emptyList())
        assertTrue(process.terminate(240_000))
        assertEquals(listOf(240_000L), fixture.helper.stopTimeouts)

        val failed = fixture(LinuxHelperReady("READY 42424", 42_424), alive = true, stopFailure = true)
        val failingProcess = failed.launcher.start(failed.executable, 11_002, emptyList())
        val failure = assertThrows(IOException::class.java) { failingProcess.terminate(1) }
        assertEquals("Could not stop the Linux ByeDPI helper lease", failure.message)
        assertTrue(failure.cause is LinuxHelperBrokerException)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `launcher preserves broker IO failures and wraps unexpected failures`() {
        val ioFixture = fixture(LinuxHelperReady("READY 42424", 42_424), alive = true)
        ioFixture.helper.startFailure = IOException("broker unavailable")
        val ioFailure = assertThrows(IOException::class.java) {
            ioFixture.launcher.start(ioFixture.executable, 11_003, emptyList())
        }
        assertEquals("broker unavailable", ioFailure.message)

        val runtimeFixture = fixture(LinuxHelperReady("READY 42424", 42_424), alive = true)
        runtimeFixture.helper.startFailure = IllegalStateException("unexpected broker failure")
        val wrapped = assertThrows(IOException::class.java) {
            runtimeFixture.launcher.start(runtimeFixture.executable, 11_004, emptyList())
        }
        assertEquals("Could not start the Linux ByeDPI process", wrapped.message)
        assertTrue(wrapped.cause is IllegalStateException)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `cancel pending start converts helper failure into false`() {
        val fixture = fixture(LinuxHelperReady("READY 42424", 42_424), alive = true)
        assertFalse(fixture.launcher.cancelPendingStart())
        fixture.helper.cancelResult = true
        assertTrue(fixture.launcher.cancelPendingStart())
        fixture.helper.cancelFailure = IllegalStateException("broker unavailable")
        assertFalse(fixture.launcher.cancelPendingStart())
        assertEquals(listOf(120_000L, 120_000L, 120_000L), fixture.helper.cancelTimeouts)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `managed process reports an externally exited process before helper exit`() {
        val executable = Files.createTempFile(temp, "bundled-", ".bin")
        val runtime = Files.createTempFile(temp, "runtime-", ".bin")
        Files.write(executable, byteArrayOf(1, 2, 3, 4))
        Files.write(runtime, byteArrayOf(1, 2, 3, 4))
        val helper = FakeHelper()
        var alive = true
        val launcher = LinuxByeDpiProcessLauncher(runtime, helper) { alive }
        val process = launcher.start(executable, 11_005, emptyList())

        alive = false

        assertFalse(process.isAlive())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `process identity probe distinguishes live and missing identities`() {
        assertTrue(LinuxByeDpiProcessLauncher.isProcessAlive(ProcessHandle.current().pid()))
        assertFalse(LinuxByeDpiProcessLauncher.isProcessAlive(Long.MAX_VALUE))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `launcher rejects executable digest mismatch before calling helper`() {
        val executable = Files.write(temp.resolve("bundled"), byteArrayOf(1, 2, 3))
        val runtime = Files.write(temp.resolve("runtime"), byteArrayOf(3, 2, 1))
        val helper = FakeHelper()
        val launcher = LinuxByeDpiProcessLauncher(runtime, helper) { true }

        val failure = assertThrows(IllegalArgumentException::class.java) {
            launcher.start(executable, 10_802, emptyList())
        }

        assertEquals("Installed ByeDPI runtime does not match the bundled build", failure.message)
        assertEquals(0, helper.startCount)
    }

    private fun fixture(
        ready: LinuxHelperReady,
        alive: Boolean,
        exited: Boolean = false,
        stopFailure: Boolean = false,
    ): Fixture {
        val executable = Files.createTempFile(temp, "bundled-", ".bin")
        val runtime = Files.createTempFile(temp, "runtime-", ".bin")
        Files.write(executable, byteArrayOf(1, 2, 3, 4))
        Files.write(runtime, byteArrayOf(1, 2, 3, 4))
        val helper = FakeHelper(ready, exited, stopFailure)
        return Fixture(executable, helper, LinuxByeDpiProcessLauncher(runtime, helper) { alive })
    }

    private data class ReadinessCase(
        val name: String,
        val ready: LinuxHelperReady,
        val alive: Boolean,
        val exited: Boolean,
        val failureMessage: String?,
        val stopFailure: Boolean = false,
    ) {
        override fun toString(): String = name
    }

    private data class Fixture(
        val executable: Path,
        val helper: FakeHelper,
        val launcher: LinuxByeDpiProcessLauncher,
    )

    private class FakeHelper(
        ready: LinuxHelperReady = LinuxHelperReady("READY 42424", 42_424),
        exited: Boolean = false,
        var stopFailure: Boolean = false,
    ) : LinuxByeDpiHelper {
        private val exitSignal = CompletableFuture<Int>().also { if (exited) it.complete(9) }
        val stopTimeouts = mutableListOf<Long>()
        val cancelTimeouts = mutableListOf<Long>()
        val pendingStops = mutableListOf<String>()
        var requestedLeaseId: String? = null
            private set
        var reportPendingStart = false
        var startCount = 0
            private set
        var startTimeout: Long? = null
            private set
        var payload: JSONObject? = null
            private set
        var startFailure: Throwable? = null
        var cancelFailure: Throwable? = null
        var cancelResult = false

        private val lease = LinuxHelperSessionLease("test-lease", ready, exitSignal) { timeout ->
            stopTimeouts += timeout
            if (stopFailure) throw LinuxHelperBrokerException("stop rejected")
            if (!exitSignal.isDone) exitSignal.complete(0)
        }

        override fun stop(leaseId: String, timeoutMillis: Long) {
            pendingStops += leaseId
            lease.stop(timeoutMillis)
        }

        override fun cancelPendingStart(timeoutMillis: Long): Boolean {
            cancelTimeouts += timeoutMillis
            cancelFailure?.let { throw it }
            return cancelResult
        }

        override fun start(
            leaseId: String,
            payload: JSONObject,
            timeoutMillis: Long,
            onCleanupFailed: (String) -> Unit,
        ): LinuxHelperSessionLease {
            startCount += 1
            requestedLeaseId = leaseId
            startTimeout = timeoutMillis
            this.payload = payload
            startFailure?.let {
                if (reportPendingStart) onCleanupFailed(leaseId)
                throw it
            }
            return lease
        }
    }

    companion object {
        @JvmStatic
        fun readinessCases(): Stream<Any> = Stream.of<Any>(
            ReadinessCase(
                "accepts matching readiness and live process",
                LinuxHelperReady("READY 42424", 42_424),
                true,
                false,
                null,
            ),
            ReadinessCase(
                "rejects missing process identity",
                LinuxHelperReady("READY", null),
                true,
                false,
                "Linux ByeDPI helper returned no process identity",
            ),
            ReadinessCase(
                "rejects mismatched readiness token",
                LinuxHelperReady("READY 99999", 42_424),
                true,
                false,
                "Linux ByeDPI helper exited or returned invalid readiness metadata",
            ),
            ReadinessCase(
                "rejects process that is no longer alive",
                LinuxHelperReady("READY 42424", 42_424),
                false,
                false,
                "Linux ByeDPI helper exited or returned invalid readiness metadata",
            ),
            ReadinessCase(
                "rejects completed exit signal",
                LinuxHelperReady("READY 42424", 42_424),
                true,
                true,
                "Linux ByeDPI helper exited or returned invalid readiness metadata",
            ),
            ReadinessCase(
                "suppresses lease stop failure when readiness is rejected",
                LinuxHelperReady("invalid", 42_424),
                true,
                false,
                "Linux ByeDPI helper exited or returned invalid readiness metadata",
                stopFailure = true,
            ),
        )
    }
}
