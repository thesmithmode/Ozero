package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

class LinuxByeDpiProcessLauncherLifecycleMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `ready lease becomes a managed process and termination applies helper timeout floor`() {
        val fixture = executableFixture()
        var observedTimeout = -1L
        val exit = CompletableFuture<Int>()
        val lease = lease(pid = 4321, exit = exit) { observedTimeout = it }
        val launcher = LinuxByeDpiProcessLauncher(
            runtimePath = fixture.second,
            helper = FixedLinuxByeDpiHelper(lease),
            processAlive = { it == 4321L },
        )

        val process = launcher.start(fixture.first, 24_321, listOf("-s5", "value with spaces"))

        assertEquals(4321L, process.pid)
        assertTrue(process.isAlive())
        assertTrue(process.terminate(5))
        assertEquals(120_000L, observedTimeout)
        exit.complete(0)
        assertFalse(process.isAlive())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `launcher stops lease when readiness metadata is inconsistent`() {
        val fixture = executableFixture()
        var stopped = 0
        val lease = lease(pid = 4321, ready = "READY 7") { stopped++ }
        val launcher = LinuxByeDpiProcessLauncher(
            runtimePath = fixture.second,
            helper = FixedLinuxByeDpiHelper(lease),
            processAlive = { true },
        )

        val failure = assertThrows(IOException::class.java) {
            launcher.start(fixture.first, 24_321, emptyList())
        }

        assertEquals("Linux ByeDPI helper exited or returned invalid readiness metadata", failure.message)
        assertEquals(1, stopped)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `launcher stops lease when helper reports a pid that is no longer alive`() {
        val fixture = executableFixture()
        var stopped = 0
        val lease = lease(pid = 4321) { stopped++ }
        val launcher = LinuxByeDpiProcessLauncher(
            runtimePath = fixture.second,
            helper = FixedLinuxByeDpiHelper(lease),
            processAlive = { false },
        )

        assertThrows(IOException::class.java) { launcher.start(fixture.first, 24_321, emptyList()) }
        assertEquals(1, stopped)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `launcher stops lease when helper omits the process identity`() {
        val fixture = executableFixture()
        var stopped = 0
        val lease = lease(pid = null) { stopped++ }
        val launcher = LinuxByeDpiProcessLauncher(
            runtimePath = fixture.second,
            helper = FixedLinuxByeDpiHelper(lease),
            processAlive = { true },
        )

        val failure = assertThrows(IOException::class.java) {
            launcher.start(fixture.first, 24_321, emptyList())
        }

        assertEquals("Linux ByeDPI helper returned no process identity", failure.message)
        assertEquals(1, stopped)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `launcher wraps helper failures and does not attempt lease cleanup without a lease`() {
        val fixture = executableFixture()
        val helperFailure = IllegalStateException("helper rejected request")
        val launcher = LinuxByeDpiProcessLauncher(
            runtimePath = fixture.second,
            helper = object : LinuxByeDpiHelper {
                override fun stop(leaseId: String, timeoutMillis: Long): Unit =
                    error("Unexpected pending lease cleanup")

                override fun cancelPendingStart(timeoutMillis: Long): Boolean = false
                override fun start(
                    leaseId: String,
                    payload: JSONObject,
                    timeoutMillis: Long,
                    onCleanupFailed: (String) -> Unit,
                ): LinuxHelperSessionLease =
                    throw helperFailure
            },
            processAlive = { true },
        )

        val failure = assertThrows(IOException::class.java) {
            launcher.start(fixture.first, 24_321, emptyList())
        }

        assertEquals("Could not start the Linux ByeDPI process", failure.message)
        assertEquals(helperFailure, failure.cause)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `launcher rejects executable when installed runtime digest differs`() {
        val bundled = Files.write(temp.resolve("bundled"), byteArrayOf(1, 2, 3))
        val installed = Files.write(temp.resolve("installed"), byteArrayOf(4, 5, 6))
        var startCalled = false
        val helper = object : LinuxByeDpiHelper {
            override fun stop(leaseId: String, timeoutMillis: Long): Unit =
                error("Unexpected pending lease cleanup")

            override fun cancelPendingStart(timeoutMillis: Long): Boolean = false
            override fun start(
                leaseId: String,
                payload: JSONObject,
                timeoutMillis: Long,
                onCleanupFailed: (String) -> Unit,
            ): LinuxHelperSessionLease {
                startCalled = true
                error("helper must not start when runtime digest differs")
            }
        }

        val failure = assertThrows(IllegalArgumentException::class.java) {
            LinuxByeDpiProcessLauncher(installed, helper).start(bundled, 24_321, emptyList())
        }

        assertEquals("Installed ByeDPI runtime does not match the bundled build", failure.message)
        assertFalse(startCalled)
    }

    @Test
    fun `cancel pending start converts helper exceptions to false`() {
        val launcher = LinuxByeDpiProcessLauncher(
            helper = object : LinuxByeDpiHelper {
                override fun stop(leaseId: String, timeoutMillis: Long): Unit =
                    error("Unexpected pending lease cleanup")

                override fun cancelPendingStart(timeoutMillis: Long): Boolean = error("broker unavailable")
                override fun start(
                    leaseId: String,
                    payload: JSONObject,
                    timeoutMillis: Long,
                    onCleanupFailed: (String) -> Unit,
                ): LinuxHelperSessionLease =
                    error("unused")
            },
        )

        assertFalse(launcher.cancelPendingStart())

        val accepted = LinuxByeDpiProcessLauncher(
            helper = object : LinuxByeDpiHelper {
                override fun stop(leaseId: String, timeoutMillis: Long): Unit =
                    error("Unexpected pending lease cleanup")

                override fun cancelPendingStart(timeoutMillis: Long): Boolean = true
                override fun start(
                    leaseId: String,
                    payload: JSONObject,
                    timeoutMillis: Long,
                    onCleanupFailed: (String) -> Unit,
                ): LinuxHelperSessionLease =
                    error("unused")
            },
        )
        assertTrue(accepted.cancelPendingStart())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `fixed SOCKS port reaches the Linux helper and readiness probe unchanged`() {
        val (bundled, installed) = executableFixture()
        assertTrue(bundled.toFile().setExecutable(true))
        val requestedPorts = mutableListOf<Int>()
        var stops = 0
        val helper = object : LinuxByeDpiHelper {
            override fun stop(leaseId: String, timeoutMillis: Long): Unit =
                error("Unexpected pending lease cleanup")

            override fun cancelPendingStart(timeoutMillis: Long) = false
            override fun start(
                leaseId: String,
                payload: JSONObject,
                timeoutMillis: Long,
                onCleanupFailed: (String) -> Unit,
            ): LinuxHelperSessionLease {
                requestedPorts += payload.getInt("listenPort")
                return lease { stops++ }
            }
        }
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = bundled,
            processLauncher = LinuxByeDpiProcessLauncher(installed, helper) { true },
            availabilityProvider = { ByeDpiDesktopCapabilities(true, true, true, "ready") },
            portAllocator = { error("A fixed port must not be reallocated") },
            readinessProbe = { port -> port == requestedPorts.single() },
        )

        engine.start("""{"socksPort":65535}""").use { session ->
            assertEquals(65535, session.port)
            assertEquals(listOf(65535), requestedPorts)
            assertEquals(ByeDpiDesktopEngine.State.Running(4321L, 65535), engine.state())
        }
        assertEquals(1, stops)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
    }

    private fun executableFixture(): Pair<Path, Path> {
        val contents = byteArrayOf(1, 3, 3, 7)
        val bundled = Files.write(temp.resolve("bundled-ciadpi"), contents)
        val installed = Files.write(temp.resolve("installed-ciadpi"), contents)
        return bundled to installed
    }

    private fun lease(
        pid: Long? = 4321,
        ready: String? = "READY 4321",
        exit: CompletableFuture<Int> = CompletableFuture(),
        stop: (Long) -> Unit = {},
    ) = LinuxHelperSessionLease(
        leaseId = "fixture-lease",
        ready = LinuxHelperReady(ready = ready, pid = pid),
        exitSignal = exit,
        stopAction = stop,
    )

    private class FixedLinuxByeDpiHelper(private val lease: LinuxHelperSessionLease) : LinuxByeDpiHelper {
        override fun stop(leaseId: String, timeoutMillis: Long): Unit =
            error("Unexpected pending lease cleanup")

        override fun cancelPendingStart(timeoutMillis: Long): Boolean = false

        override fun start(

            leaseId: String,

            payload: JSONObject,

            timeoutMillis: Long,

            onCleanupFailed: (String) -> Unit,

        ): LinuxHelperSessionLease = lease
    }
}
