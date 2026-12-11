package ru.ozero.desktop.engines.masterdns

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MasterDnsAvailabilityAndConflictMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `availability rejects missing and non regular executable paths`() {
        val workRoot = directory.resolve("work")
        val missingPath = directory.resolve("missing-client")
        val missing = MasterDnsDesktopAdapter(missingPath, workRoot)
        val directoryPath = Files.createDirectory(directory.resolve("client-directory"))
        val directoryAdapter = MasterDnsDesktopAdapter(directoryPath, workRoot)

        assertEquals(
            MasterDnsDesktopAvailability.Unavailable("MasterDNS executable not found: $missingPath"),
            missing.availability(),
        )
        assertTrue(
            (directoryAdapter.availability() as MasterDnsDesktopAvailability.Unavailable).reason
                .startsWith("MasterDNS executable not found:")
        )
    }

    @Test
    fun `availability requires an executable bit on non Windows platforms`() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val binary = Files.createFile(directory.resolve("masterdns-client"))
        Files.setPosixFilePermissions(binary, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        val adapter = MasterDnsDesktopAdapter(binary, directory.resolve("work"))

        withOsName("Linux") {
            val availability = adapter.availability()
            assertEquals(
                MasterDnsDesktopAvailability.Unavailable("MasterDNS executable is not executable: $binary"),
                availability,
            )
        }
    }

    @Test
    fun `availability accepts a regular binary on Windows and executable binaries elsewhere`() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val binary = Files.createFile(directory.resolve("masterdns-client"))
        val adapter = MasterDnsDesktopAdapter(binary, directory.resolve("work"))

        withOsName("Windows 11") {
            assertEquals(MasterDnsDesktopAvailability.Available(binary), adapter.availability())
        }

        Files.setPosixFilePermissions(
            binary,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        withOsName("Linux") {
            assertEquals(MasterDnsDesktopAvailability.Available(binary), adapter.availability())
        }
    }

    @Test
    fun `conflict diagnostics recognize case insensitive bind phrases and retry at most once`() {
        val recognizedOutputs = listOf(
            "LISTEN TCP 127.0.0.1:18000: BIND: ADDRESS ALREADY IN USE\n",
            "listen tcp 127.0.0.1:18000: bind: only one usage of each socket address\n",
        )

        recognizedOutputs.forEachIndexed { index, output ->
            val conflicts = FakeProcess(output).apply { finish(0) }
            val ready = FakeProcess()
            val launchedPorts = mutableListOf<Int>()
            var retryAllocations = 0
            val adapter = createAdapter(
                index,
                conflicts,
                ready,
                socksReady = { port ->
                    launchedPorts += port
                    port == 18_001
                },
                retryAllocator = {
                    retryAllocations++
                    18_001
                },
            )

            val state = adapter.start(config())

            assertTrue(state is MasterDnsDesktopState.Running, output)
            assertEquals(listOf(18_000, 18_001), launchedPorts, output)
            assertEquals(1, retryAllocations, output)
            adapter.stop()
            assertTrue(Files.list(directory.resolve("work-$index")).use { it.findAny().isEmpty })
        }
    }

    @Test
    fun `non matching listener strings do not allocate a replacement port`() {
        val nonConflicts = listOf(
            "listen tcp 127.0.0.1:18001: bind: address already in use",
            "listen tcp 0.0.0.0:18000: bind: address already in use",
            "listen tcp 127.0.0.1:18000: only one usage of each socket address",
            "resolver: address already in use",
        )

        nonConflicts.forEachIndexed { index, output ->
            val failed = FakeProcess(output).apply { finish(2) }
            var launches = 0
            var retryAllocations = 0
            val adapter = createAdapter(
                index + 10,
                failed,
                FakeProcess(),
                socksReady = {
                    launches++
                    true
                },
                retryAllocator = {
                    retryAllocations++
                    18_001
                },
            )

            val state = adapter.start(config())

            assertEquals("MasterDNS exited during startup (exit=2)", (state as MasterDnsDesktopState.Failed).reason)
            assertEquals(1, launches)
            assertEquals(0, retryAllocations)
            assertTrue(Files.list(directory.resolve("work-${index + 10}")).use { it.findAny().isEmpty })
        }
    }

    private fun createAdapter(
        suffix: Int,
        first: FakeProcess,
        second: FakeProcess,
        socksReady: (Int) -> Boolean,
        retryAllocator: () -> Int,
    ): MasterDnsDesktopAdapter {
        val executable = Files.createFile(directory.resolve("client-$suffix"))
        if ("posix" in directory.fileSystem.supportedFileAttributeViews()) {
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
        var launches = 0
        val adapter = MasterDnsDesktopAdapter(
            executable = executable,
            privateWorkRoot = directory.resolve("work-$suffix"),
            processLauncher = { _, _, _, _ -> if (launches++ == 0) first else second },
            readinessProbe = { _, port, _, _, _ -> socksReady(port) },
            allocateRetryPort = retryAllocator,
        )
        return adapter
    }

    private fun config() = MasterDnsDesktopConfig(
        configToml = "ENCRYPTION_KEY = \"test\"",
        resolvers = listOf("1.1.1.1"),
        socksPort = 18_000,
    )

    private fun withOsName(osName: String, action: () -> Unit) {
        val previous = System.getProperty("os.name")
        try {
            System.setProperty("os.name", osName)
            action()
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    private class FakeProcess(private val output: String = "") : Process() {
        private val exited = CompletableFuture<Process>()
        private var alive = true
        private var exitCode = 0

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(output.toByteArray())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitValue()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else exitCode
        override fun destroy() = finish(0)
        override fun destroyForcibly(): Process = this.also { finish(137) }
        override fun isAlive(): Boolean = alive
        override fun onExit(): CompletableFuture<Process> = exited

        fun finish(code: Int) {
            alive = false
            exitCode = code
            exited.complete(this)
        }
    }
}
