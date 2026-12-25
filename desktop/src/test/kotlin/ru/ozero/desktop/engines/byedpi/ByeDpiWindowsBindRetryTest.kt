package ru.ozero.desktop.engines.byedpi

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts

/** Exercises the actual pinned Windows executable, not a simulated stderr transcript. */
@EnabledOnOs(OS.WINDOWS)
class ByeDpiWindowsBindRetryTest {
    @TempDir
    lateinit var temp: Path

    @AfterEach
    fun removeExecutable() {
        // Windows may still hold an image mapping briefly after waitFor reports process exit.
        val executable = temp.resolve("ciadpi.exe")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (true) {
            try {
                Files.deleteIfExists(executable)
                return
            } catch (locked: AccessDeniedException) {
                if (System.nanoTime() >= deadline) throw locked
                Thread.sleep(50)
            }
        }
    }

    @Test
    @Timeout(20)
    fun `occupied listener after preflight causes a fresh process and working SOCKS session`() {
        val executable = temp.resolve("ciadpi.exe")
        val resource = checkNotNull(
            javaClass.classLoader.getResourceAsStream("native/byedpi/windows-x86_64/ciadpi.exe"),
        )
        resource.use { Files.copy(it, executable) }
        ServerSocket().use { occupied ->
            occupied.reuseAddress = false
            occupied.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
            val firstPort = occupied.localPort
            // Verify the pinned runtime's actual error before exercising retry.
            val probe = ProcessBuilder(
                executable.toString(), "--ip", "127.0.0.1", "--port", firstPort.toString(), "-N",
            ).redirectErrorStream(true).start()
            try {
                assertTrue(probe.waitFor(5, TimeUnit.SECONDS), "collision probe did not exit")
                assertNotEquals(0, probe.exitValue())
                val output = probe.inputStream.bufferedReader().use { it.readText().trim() }
                assertTrue(
                    output.lineSequence().any { it == "bind: 10013" || it == "bind: 10048" },
                    "Expected a Windows bind error, got $output",
                )
            } finally {
                if (probe.isAlive) {
                    probe.destroyForcibly()
                    probe.waitFor(5, TimeUnit.SECONDS)
                }
            }
            var allocations = 0
            var firstChecks = 0
            val launched = mutableListOf<ByeDpiManagedProcess>()
            val launcher = JvmByeDpiProcessLauncher()
            val engine = ByeDpiDesktopEngine.forTesting(
                executable = executable,
                startupTimeoutMillis = 5_000,
                shutdownTimeoutMillis = 1_500,
                processLauncher = ByeDpiProcessLauncher { binary, port, arguments ->
                    launcher.start(binary, port, arguments).also { launched.add(it) }
                },
                availabilityProvider = { ByeDpiDesktopCapabilities(true, true, true, "ready") },
                portAllocator = { if (allocations++ == 0) firstPort else DesktopLoopbackPorts.allocate() },
                isPortTaken = { port ->
                    if (port == firstPort && firstChecks++ == 0) false else DesktopLoopbackPorts.isTaken(port)
                },
            )
            try {
                engine.start("{\"socksPort\":0}").use { session ->
                    assertEquals(2, launched.size)
                    assertEquals(2, allocations)
                    assertNotEquals(firstPort, session.port)
                    assertTrue(occupied.isBound && !occupied.isClosed)
                }
            } finally {
                engine.close()
            }
            assertTrue(launched.none { it.isAlive() }, "ByeDPI process survived shutdown")
        }
    }
}
