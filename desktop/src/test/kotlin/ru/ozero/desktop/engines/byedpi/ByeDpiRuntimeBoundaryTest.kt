package ru.ozero.desktop.engines.byedpi

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

class ByeDpiRuntimeBoundaryTest {
    private val available = ByeDpiDesktopCapabilities(true, true, true, "ready")

    @Test
    fun `automatic allocation avoids a busy port and oversized explicit ports cannot wrap`(@TempDir temp: Path) {
        val binary = Files.createFile(temp.resolve("ciadpi"))
        assertTrue(binary.toFile().setExecutable(true))
        var allocated = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            binary,
            availabilityProvider = { available },
            processLauncher = ByeDpiProcessLauncher { _, port, _ ->
                allocated = port
                throw IOException("offline")
            },
        )
        for (value in listOf("4294967296", "-4294967296", "9223372036854775807")) {
            assertThrows(IllegalArgumentException::class.java) { engine.start("""{"socksPort":$value}""") }
        }
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val busy = assertThrows(IllegalStateException::class.java) {
                engine.start("""{"socksPort":${server.localPort}}""")
            }
            assertEquals("ByeDPI SOCKS port is unavailable", busy.message)
            assertEquals(0, allocated)
            val failure = assertThrows(IllegalStateException::class.java) { engine.start("""{"socksPort":0}""") }
            assertEquals("offline", failure.cause?.message)
            assertTrue(allocated in 1..65535 && allocated != server.localPort)
        }
    }

    @Test
    fun `standalone startup prefers pending cleanup diagnostics and falls back when errors lack messages`() {
        for (cleaned in listOf(true, false)) {
            for (runtime in listOf(null, IOException(), IOException("launch"))) {
                for (detail in listOf(null, IOException(), IOException("diagnostic"))) {
                    assertStartupFailure(cleaned, runtime, detail)
                }
            }
        }
    }

    private fun assertStartupFailure(cleaned: Boolean, runtime: IOException?, detail: IOException?) {
        val result = startStandaloneByeDpi(
            available,
            DesktopByeDpiSettings(),
            false,
            connectRuntime = { _, _, _, _ ->
                if (runtime != null) throw runtime
                DesktopVpnController.State.FAILED
            },
            startupCleanupComplete = { cleaned },
            failure = { detail },
        ).get(5, TimeUnit.SECONDS)
        val reason = when {
            runtime == null -> detail?.message
            cleaned -> runtime.message
            else -> detail?.message ?: runtime.message
        }
        val message = reason ?: "Не удалось запустить ByeDPI."
        val expected = DesktopEngineStartOutcome.Failed(cleaned, message)
        assertEquals(expected, result)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `missing host information denies extraction and startup before native or helper calls`(@TempDir temp: Path) {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        val binary = temp.resolve("ciadpi")
        val engine = ByeDpiDesktopEngine.forTesting(
            binary,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> error("Unexpected launch") },
            availabilityProvider = { available },
        )
        try {
            for (property in listOf("os.name", "os.arch")) {
                System.setProperty("os.name", "Windows 11")
                System.setProperty("os.arch", "amd64")
                System.clearProperty(property)
                val availability = BundledByeDpiRuntime.currentAvailability()
                assertFalse(availability.runtimePlatformSupported)
                assertFalse(availability.availableForFullTunnel)
                val failure = assertThrows(IllegalArgumentException::class.java) { engine.start("{}") }
                assertEquals(availability.reason, failure.message)
                assertThrows(IllegalArgumentException::class.java) { BundledByeDpiRuntime() }
                assertNull(ByeDpiDesktopArguments.parse("--tfo"))
            }
            val error = assertThrows(IllegalStateException::class.java) {
                LinuxByeDpiProcessLauncher().start(binary, 1080, emptyList())
            }
            assertEquals("Linux ByeDPI launcher can only run on Linux", error.message)
        } finally {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", arch)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows extraction tolerates empty reads and cleanup after external file removal`() {
        val os = System.setProperty("os.name", "Windows 11")
        val arch = System.setProperty("os.arch", "amd64")
        val loader = object : ClassLoader(null) {
            override fun getResourceAsStream(name: String): InputStream =
                object : ByteArrayInputStream(name.toByteArray()) {
                    var first = true
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (!first) return super.read(buffer, offset, length)
                        first = false
                        return 0
                    }
                }
        }
        try {
            BundledByeDpiRuntime(classLoader = loader).use {
                assertEquals("native/byedpi/windows-x86_64/ciadpi.exe", Files.readString(it.executable))
                assertEquals("native/byedpi/windows-x86_64/LICENSE", Files.readString(it.licenseFile))
                Files.delete(it.licenseFile)
                Files.delete(it.executable)
                Files.delete(it.executable.parent)
            }
        } finally {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", arch)
        }
    }

    @Test
    fun `SOCKS readiness retries truncated and wrong version replies`(@TempDir temp: Path) {
        val executable = Files.createFile(temp.resolve("ciadpi"))
        assertTrue(executable.toFile().setExecutable(true))
        val process = object : ByeDpiManagedProcess {
            override val pid = 123L
            override val exitSignal = CompletableFuture<Int>()
            override fun drainOutputWithoutLogging() = Unit
            override fun isAlive() = !exitSignal.isDone
            override fun terminate(timeoutMillis: Long) = exitSignal.complete(0)
        }
        ServerSocket().use { server ->
            server.soTimeout = 5_000
            lateinit var responder: CompletableFuture<Void>
            fun respond() {
                for (reply in listOf(byteArrayOf(5), byteArrayOf(4, 0), byteArrayOf(5, 0))) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        assertArrayEquals(byteArrayOf(5, 1, 0), socket.getInputStream().readNBytes(3))
                        socket.getOutputStream().write(reply)
                    }
                }
            }
            val engine = ByeDpiDesktopEngine.forTesting(
                executable,
                processLauncher = ByeDpiProcessLauncher { _, port, _ ->
                    server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 3)
                    responder = CompletableFuture.runAsync(::respond)
                    process
                },
                availabilityProvider = { available },
            )
            engine.start("""{"socksPort":0}""").use { session ->
                responder.get(5, TimeUnit.SECONDS)
                assertEquals(server.localPort, session.port)
                assertTrue(session.isAlive())
            }
            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
        }
    }
}
