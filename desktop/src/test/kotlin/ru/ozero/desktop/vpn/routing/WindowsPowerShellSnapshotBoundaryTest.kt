package ru.ozero.desktop.vpn.routing

import com.sun.jna.Memory
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator.PowerShellRunner
import ru.ozero.desktop.vpn.windows.FakeWindowsLibrary

class WindowsPowerShellSnapshotBoundaryTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `system directory must be an existing absolute path within the native buffer`() {
        fun lookup(path: Path, length: Int = path.toString().length): Path {
            val library = FakeWindowsLibrary()
            library.onInt = { name, args ->
                assertEquals("GetSystemDirectoryW", name)
                assertEquals(32768, args[1])
                (args[0] as Memory).setWideString(0, path.toString())
                length
            }
            return PowerShellRunner.resolveSystemDirectory { library }
        }
        assertEquals(root, lookup(root))
        for (invalid in listOf(0, -1, 32768, 32769)) {
            assertThrows(RouteConfigurationException::class.java) { lookup(root, invalid) }
        }
        for (invalid in listOf(Path.of("System32"), root.resolve("missing"), Files.createFile(root.resolve("file")))) {
            assertThrows(RouteConfigurationException::class.java) { lookup(invalid) }
        }
    }

    @Test
    fun `system directory errors retain library and native lookup failures`() {
        val failure = UnsatisfiedLinkError("kernel")
        val missing = assertThrows(RouteConfigurationException::class.java) {
            PowerShellRunner.resolveSystemDirectory { throw failure }
        }
        assertEquals(failure, missing.cause)
        val broken = FakeWindowsLibrary().apply { onInt = { _, _ -> throw failure } }
        val call = assertThrows(RouteConfigurationException::class.java) {
            PowerShellRunner.resolveSystemDirectory { broken }
        }
        assertEquals(failure, call.cause)
    }

    @Test
    fun `missing executable or trusted module directory aborts before launch`() {
        val system = root.resolve("System32")
        val home = Files.createDirectories(system.resolve("WindowsPowerShell/v1.0"))
        for (directory in listOf(system, system.root)) {
            assertThrows(RouteConfigurationException::class.java) {
                WindowsRouteConfigurator.PowerShellRunner(directory) { error("Unexpected launch") }
            }
        }
        Files.createFile(home.resolve("powershell.exe"))
        assertThrows(RouteConfigurationException::class.java) {
            WindowsRouteConfigurator.PowerShellRunner(system) { error("Unexpected launch") }
        }
    }

    @Test
    fun `route selection rejects zero upstream index and a different destination family`() {
        val invalid = listOf(
            "ROUTE|7|0|192.0.2.1|0.0.0.0/0|10|True" to "Invalid values in upstream route snapshot",
            "ROUTE|7|3|192.0.2.1|::/0|10|True" to "Upstream route snapshot has a mismatched IP family",
        )
        for ((record, message) in invalid) {
            val failure = assertThrows(RouteConfigurationException::class.java) {
                runner(record).findRoute("ozero", "198.51.100.8")
            }
            assertEquals(message, failure.message)
        }
    }

    @Test
    fun `unrelated rows with matching field counts are ignored but malformed route metrics fail`() {
        val route = runner("INFO|x|x|x\nROUTE|7|0.0.0.0|9")
        assertEquals(listOf(RouteEntry("0.0.0.0/0", 7, "0.0.0.0", 9)), route.existingRoutes("0.0.0.0/0"))
        val dns = runner("DNS|bad\nINFO|IPv4|bad\nDNS|IPv4|STATIC|192.0.2.1\nDNS|IPv6|AUTO|")
        assertEquals(WindowsDnsSnapshot(listOf("192.0.2.1"), emptyList()), dns.snapshot(7))
        val failure = assertThrows(RouteConfigurationException::class.java) {
            runner("ROUTE|7|0.0.0.0|invalid").existingRoutes("0.0.0.0/0")
        }
        assertEquals("Invalid metric in route snapshot", failure.message)
    }

    @Test
    fun `nonzero exit bounds diagnostic text and omits the separator for empty output`() {
        for (output in listOf("   ", "a".repeat(8192))) {
            val failure = assertThrows(RouteConfigurationException::class.java) {
                runner(output, status = 13).findBridgeAdapter("ozero")
            }
            val detail = if (output.isBlank()) "" else ": " + "a".repeat(4096)
            assertEquals("Windows route command failed with status 13$detail", failure.message)
        }
    }

    private fun runner(output: String, status: Int = 0): WindowsRouteConfigurator.PowerShellRunner {
        val system = Files.createTempDirectory(root, "system")
        val home = system.resolve("WindowsPowerShell/v1.0")
        Files.createDirectories(home.resolve("Modules"))
        Files.createFile(home.resolve("powershell.exe"))
        return WindowsRouteConfigurator.PowerShellRunner(system) {
            object : Process() {
                override fun getInputStream() = ByteArrayInputStream(output.toByteArray())
                override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
                override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
                override fun waitFor() = status
                override fun waitFor(timeout: Long, unit: TimeUnit) = true
                override fun exitValue() = status
                override fun destroy() = Unit
            }
        }
    }
}
