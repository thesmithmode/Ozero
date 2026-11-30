package ru.ozero.desktop.engines.masterdns

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MasterDnsDesktopAdapterLifecycleTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `launcher failure removes private startup files`() {
        val workRoot = directory.resolve("masterdns-work")
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _, _ -> throw IllegalStateException("startup rejected") },
        )

        val state = adapter.start(config())

        assertTrue(state is MasterDnsDesktopState.Failed)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `readiness timeout forcibly stops child and removes private files`() {
        val workRoot = directory.resolve("masterdns-work")
        val child = FakeProcess(cooperativeStop = false)
        var currentTime = 0L
        val adapter = createAdapter(
            workRoot = workRoot,
            startupTimeoutMillis = 500,
            processLauncher = { _, _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> false },
            nanoTime = { currentTime },
            waitForStartup = { milliseconds -> currentTime += TimeUnit.MILLISECONDS.toNanos(milliseconds) },
        )

        val state = adapter.start(config())

        assertTrue(state is MasterDnsDesktopState.Failed)
        assertEquals(1, child.destroyCalls)
        assertEquals(1, child.destroyForciblyCalls)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `stop terminates ready child and removes its private session directory`() {
        val workRoot = directory.resolve("masterdns-work")
        val child = FakeProcess(cooperativeStop = false)
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> true },
        )

        val state = adapter.start(config()) as MasterDnsDesktopState.Running
        val runDirectory = state.logFile.parent
        assertTrue(Files.isDirectory(runDirectory))

        adapter.stop()

        assertEquals(MasterDnsDesktopState.Idle, adapter.state())
        assertEquals(1, child.destroyCalls)
        assertEquals(1, child.destroyForciblyCalls)
        assertFalse(Files.exists(runDirectory))
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    private fun createAdapter(
        workRoot: Path,
        startupTimeoutMillis: Long = 1_000,
        processLauncher: (Path, Path, Path, Path, Path) -> Process,
        readinessProbe: (String, Int, String, Int, Int) -> Boolean = { _, _, _, _, _ -> false },
        nanoTime: () -> Long = System::nanoTime,
        waitForStartup: (Long) -> Unit = {},
    ): MasterDnsDesktopAdapter {
        val executable = directory.resolve("masterdnsvpn-client")
        Files.write(executable, byteArrayOf())
        if ("posix" in executable.fileSystem.supportedFileAttributeViews()) {
            Files.setPosixFilePermissions(
                executable,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        } else {
            executable.toFile().setExecutable(true)
        }
        return MasterDnsDesktopAdapter(
            executable = executable,
            privateWorkRoot = workRoot,
            startupTimeoutMillis = startupTimeoutMillis,
            processLauncher = processLauncher,
            readinessProbe = readinessProbe,
            nanoTime = nanoTime,
            waitForStartup = waitForStartup,
        )
    }

    private fun config() = MasterDnsDesktopConfig(
        configToml = "ENCRYPTION_KEY = \"placeholder\"",
        resolvers = listOf("1.1.1.1"),
        socksPort = 18_000,
    )

    private class FakeProcess(
        private val cooperativeStop: Boolean,
    ) : Process() {
        private var alive = true
        var destroyCalls = 0
            private set
        var destroyForciblyCalls = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())

        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())

        override fun waitFor(): Int {
            if (alive) throw IllegalThreadStateException("Process is still running")
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive

        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("Process is still running")
            return 0
        }

        override fun destroy() {
            destroyCalls++
            if (cooperativeStop) alive = false
        }

        override fun destroyForcibly(): Process {
            destroyForciblyCalls++
            alive = false
            return this
        }

        override fun isAlive(): Boolean = alive
    }
}
