package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsHevTunnelServiceBackendResourceMatrixTest {
    @Test
    fun `HEV startup process and cleanup outcomes are fake driven`() {
        val root = Files.createTempDirectory("hev-backend-matrix")
        val exe = "fake executable".toByteArray()
        val dll = "fake wintun".toByteArray()
        val runtime = HevRuntimeIdentity("fixture", HevRuntimePlatform.WINDOWS_X86_64, sha256(exe), sha256(dll))
        val nativeFailures = mutableListOf<Throwable>()
        val handles = mutableListOf<FakeHevProcess>()
        val queuedProcesses = java.util.ArrayDeque<FakeHevProcess>()
        var lastStartedDirectory: Path? = null
        val backend = WindowsHevTunnelServiceBackend(
            onNativeFailure = nativeFailures::add,
            isWindowsHost = { true },
            runtimeProvider = { runtime },
            runtimeRootProvider = { create ->
                assertTrue(create)
                root
            },
            securePath = { path -> assertTrue(Files.isDirectory(path)) },
            restrictAcl = { path -> assertTrue(Files.isDirectory(path)) },
            resourceReader = { resource, _ -> if (resource.endsWith(".exe")) exe else dll },
            processStarter = { executable, config, directory ->
                assertArrayEquals(exe, Files.readAllBytes(executable))
                assertArrayEquals(dll, Files.readAllBytes(directory.resolve("wintun.dll")))
                assertTrue(Files.readString(config).contains("name: 'ozeroTest'"))
                lastStartedDirectory = directory
                queuedProcesses.removeFirst().also(handles::add)
            },
        )

        try {
            // A live process is returned and its owned runtime tree is removed on close.
            queuedProcesses.add(FakeHevProcess())
            val liveRequest = startRequest()
            val live = backend.start(liveRequest)
            val liveDirectory = root.resolve(liveRequest.leaseId.toString())
            assertTrue(live.isAlive())
            assertFalse(live.awaitExit(100L))
            assertNull(live.exitCodeOrNull())
            assertEquals("", live.diagnosticTail())
            live.close()
            assertTrue(handles[0].closed)
            assertFalse(Files.exists(liveDirectory))

            // An immediate native exit reports the exit code and diagnostic tail, then cleans up.
            val exitedRequest = startRequest()
            queuedProcesses.add(FakeHevProcess(exitDuringStartup = true, exitCode = 23, diagnostic = "boot failed"))
            val exitedDirectory = root.resolve(exitedRequest.leaseId.toString())
            val exitFailure = assertThrows(IOException::class.java) { backend.start(exitedRequest) }
            assertTrue(exitFailure.message.orEmpty().contains("code 23"))
            assertTrue(exitFailure.message.orEmpty().contains("boot failed"))
            assertTrue(handles.last().closed)
            assertFalse(Files.exists(exitedDirectory))
            assertTrue(nativeFailures.last().message.orEmpty().contains("boot failed"))

            // A process which reports timeout but has already stopped follows the native-exit path.
            val stoppedRequest = startRequest()
            queuedProcesses.add(FakeHevProcess(aliveAfterTimeout = false, exitCode = 9))
            val stoppedDirectory = root.resolve(stoppedRequest.leaseId.toString())
            assertThrows(IOException::class.java) { backend.start(stoppedRequest) }
            assertTrue(handles.last().closed)
            assertFalse(Files.exists(stoppedDirectory))

            // Cleanup failure retains ownership; retrying close removes the runtime directory.
            val retryRequest = startRequest()
            val retryHandle = FakeHevProcess(failFirstClose = true, awaitFailure = IOException("wait failed"))
            queuedProcesses.add(retryHandle)
            val retryDirectory = root.resolve(retryRequest.leaseId.toString())
            val retained = assertThrows(WindowsHevStartFailure::class.java) { backend.start(retryRequest) }
            assertTrue(Files.exists(retryDirectory))
            assertTrue(lastStartedDirectory == retryDirectory)
            retained.retainedProcess.close()
            assertTrue(retryHandle.closed)
            assertFalse(Files.exists(retryDirectory))

            // Resource identity failure happens before process creation and removes the partial tree.
            val badDigestBackend = WindowsHevTunnelServiceBackend(
                isWindowsHost = { true }, runtimeProvider = { runtime }, runtimeRootProvider = { root },
                securePath = {}, restrictAcl = {}, resourceReader = { _, _ -> byteArrayOf(1) },
                processStarter = { _, _, _ -> error("process must not start") },
            )
            val badRequest = startRequest()
            val badDirectory = root.resolve(badRequest.leaseId.toString())
            assertThrows(IOException::class.java) { badDigestBackend.start(badRequest) }
            assertFalse(Files.exists(badDirectory))
        } finally {
            Files.newDirectoryStream(root).use { entries -> entries.forEach { Files.deleteIfExists(it) } }
            Files.deleteIfExists(root)
        }
    }

    @Test
    fun `startup verifies each new service directory before writing the runtime`(@TempDir root: Path) {
        val request = startRequest()
        val app = root.resolve("Ozero")
        val runtime = app.resolve("HevRuntime")
        val lease = runtime.resolve(request.leaseId.toString())
        val verified = mutableListOf<String>()
        val bytes = "fixture".toByteArray()
        val backend = WindowsHevTunnelServiceBackend(
            isWindowsHost = { true },
            environment = { root.toString() },
            directoryAttributes = { 0 },
            executeAcl = { command ->
                if (command.last() == "/verify") verified += command[1]
                WindowsCommandResult(true, true, 0, "")
            },
            runtimeProvider = {
                windowsRuntime().copy(executableSha256 = sha256(bytes), wintunDllSha256 = sha256(bytes))
            },
            resourceReader = { _, _ ->
                assertEquals(listOf(app, runtime, lease).map(Path::toString), verified)
                bytes
            },
            processStarter = { _, _, _ -> FakeHevProcess() },
        )
        backend.start(request).use {
            assertTrue(Files.isRegularFile(lease.resolve("hev.yaml")))
        }
        assertFalse(Files.exists(lease))
        assertTrue(Files.isDirectory(runtime))
    }

    @Test
    fun `HEV start preflight accepts only an Ozero interface and the Windows runtime`() {
        val backend = WindowsHevTunnelServiceBackend()
        backend.validateStartRequest(startRequest("ozeroAbc_1"), windowsRuntime())

        assertThrows(IllegalArgumentException::class.java) {
            backend.validateStartRequest(startRequest("other0"), windowsRuntime())
        }
        assertThrows(IllegalArgumentException::class.java) {
            backend.validateStartRequest(startRequest(), linuxRuntime())
        }
    }

    @Test
    fun `HEV resource reader returns bounded contents and rejects absent empty oversized inputs`() {
        val backend = WindowsHevTunnelServiceBackend()
        val contents = byteArrayOf(1, 2, 3, 4)

        assertArrayEquals(contents, backend.readResource(ByteArrayInputStream(contents), 4))
        assertThrows(IllegalArgumentException::class.java) {
            backend.readResource(ByteArrayInputStream(contents), 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            backend.readResource(ByteArrayInputStream(byteArrayOf()), 4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            backend.readResource(ByteArrayInputStream(contents), 0)
        }
        assertThrows(IOException::class.java) {
            backend.readResource("/missing-hev-resource.bin", 8)
        }
    }

    @Test
    fun `Windows command wait reports completed nonzero child failures`() {
        val process = CompletedCommandProcess(exitCode = 7, output = "icacls denied")

        val result = awaitWindowsCommand(process, timeoutMillis = 100)

        assertTrue(result.completed)
        assertTrue(result.terminated)
        assertEquals(7, result.exitCode)
        assertEquals("icacls denied", result.output)
    }

    @Test
    fun `Windows command wait rejects a nonpositive timeout before starting the process`() {
        val process = CompletedCommandProcess(exitCode = 0, output = "")

        assertThrows(IllegalArgumentException::class.java) {
            awaitWindowsCommand(process, timeoutMillis = 0)
        }
        assertNull(process.waitTimeout)
    }

    private fun startRequest(interfaceName: String = "ozeroTest") = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        socksCredentials = SocksCredentials("u", "p"),
        interfaceName = interfaceName,
        mtu = 1400,
        ipv4Address = "10.20.30.40/32",
        ipv6Address = null,
        udpMode = false,
        wintunRingCapacityBytes = 1_048_576,
        startupGraceMillis = 100,
        routePlan = RoutePlan(
            interfaceName = interfaceName,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        ),
    )

    private fun windowsRuntime() = HevRuntimeIdentity(
        version = "2.20.0",
        platform = HevRuntimePlatform.WINDOWS_X86_64,
        executableSha256 = "a".repeat(64),
        wintunDllSha256 = "b".repeat(64),
    )

    private fun linuxRuntime() = windowsRuntime().copy(
        platform = HevRuntimePlatform.LINUX_X86_64,
        wintunDllSha256 = null,
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class FakeHevProcess(
        private val exitDuringStartup: Boolean = false,
        private val aliveAfterTimeout: Boolean = true,
        private val exitCode: Int? = null,
        private val diagnostic: String = "",
        private val awaitFailure: Throwable? = null,
        private val failFirstClose: Boolean = false,
    ) : WindowsHevServiceProcess {
        var closed = false
            private set
        private var closeAttempts = 0
        override fun isAlive(): Boolean = if (exitDuringStartup || !aliveAfterTimeout) false else !closed
        override fun awaitExit(timeoutMillis: Long): Boolean {
            assertEquals(100L, timeoutMillis)
            awaitFailure?.let { throw it }
            return exitDuringStartup
        }
        override fun exitCodeOrNull(): Int? = exitCode
        override fun diagnosticTail(): String = diagnostic
        override fun close() {
            closeAttempts++
            if (failFirstClose && closeAttempts == 1) throw IOException("simulated close failure")
            closed = true
        }
    }

    private class CompletedCommandProcess(
        private val exitCode: Int,
        output: String,
    ) : Process() {
        private val bytes = output.toByteArray()
        var waitTimeout: Long? = null
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitCode
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waitTimeout = unit.toMillis(timeout)
            return true
        }
        override fun exitValue(): Int = exitCode
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }
}
