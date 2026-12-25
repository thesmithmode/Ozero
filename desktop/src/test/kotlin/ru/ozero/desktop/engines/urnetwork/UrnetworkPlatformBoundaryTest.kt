package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.windows.WintunException
import ru.ozero.desktop.vpn.windows.WintunStartupCleanupException

class UrnetworkPlatformBoundaryTest {
    private val options = TunnelOptions(
        name = "OzeroUrnet",
        mtu = 1500,
        addresses = listOf("10.88.0.2/32", "fd88::2/128"),
    )

    @Test
    fun `route plan excludes control plane addresses on both platforms but marks only Linux`() {
        val resolver = UpstreamBypassResolver(lookup = { host ->
            val last = if (host == "api.bringyour.com") 1 else 2
            arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, last.toByte())))
        })
        for (linux in listOf(true, false)) {
            val name = if (linux) "ozero-urnet" else options.name
            val plan = UrnetworkDesktopHostAdapter.createRoutePlan(name, linux, resolver)
            assertEquals(name, plan.interfaceName)
            assertEquals(options.mtu, plan.mtu)
            assertEquals(options.addresses, plan.addresses)
            assertEquals(listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"), plan.tunnelRoutes)
            assertEquals(setOf("192.0.2.1/32", "192.0.2.2/32"), plan.bypassRoutes.toSet())
            assertEquals(if (linux) 438 else null, plan.fwmark)
            assertEquals(linux, plan.externalTunnel)
        }
    }

    @Test
    fun `staged Wintun library remains available until the tunnel closes`() {
        lateinit var staged: Path
        var closes = 0
        val tunnel = UrnetworkDesktopHostAdapter.openWindowsTunnel(
            copyRuntime = { resource, path ->
                assertEquals("/native/warp/windows-x86_64/wintun.dll", resource)
                staged = Files.writeString(path, "fixture")
            },
        ) { path, requested ->
            assertEquals(options, requested)
            assertEquals(staged, path)
            assertEquals("wintun.dll", path.fileName.toString())
            object : PacketTunnelDevice {
                override val name = requested.name
                override fun readPacket(): ByteArray? = null
                override fun writePacket(packet: ByteArray) = Unit
                override fun close() {
                    assertEquals("fixture", Files.readString(staged))
                    closes++
                }
            }
        }
        tunnel.use { assertEquals(options.name, it.name) }
        assertEquals(1, closes)
        assertFalse(Files.exists(staged.parent))
    }

    @Test
    fun `Windows adapter access denied reports service limitation without leaking staged files`() {
        lateinit var staged: Path
        val denied = WintunException("access denied", windowsError = 5)
        val failure = assertThrows(IOException::class.java) {
            UrnetworkDesktopHostAdapter.openWindowsTunnel(
                copyRuntime = { _, path -> staged = Files.writeString(path, "fixture") },
            ) { _, _ -> throw denied }
        }
        assertSame(denied, failure.cause)
        assertTrue(failure.message.orEmpty().contains("does not yet manage this adapter"))
        assertFalse(Files.exists(staged.parent))
    }

    @Test
    fun `other Wintun failures are not reported as access denied`() {
        val original = WintunException("driver unavailable", windowsError = 2)
        val failure = assertThrows(WintunException::class.java) {
            UrnetworkDesktopHostAdapter.openWindowsTunnel(
                copyRuntime = { _, path -> Files.writeString(path, "fixture") },
            ) { _, _ -> throw original }
        }
        assertSame(original, failure)
    }

    @Test
    fun `failed Wintun startup preserves the cause and retries only unfinished cleanup`() {
        for (mode in listOf("copy", "open", "cleanup", "retry")) {
            lateinit var staged: Path
            val failure = IOException(mode)
            var attempts = 0
            val error = assertThrows(IOException::class.java) {
                UrnetworkDesktopHostAdapter.openWindowsTunnel(
                    copyRuntime = { _, path ->
                        staged = Files.writeString(path, "fixture")
                        if (mode == "copy") throw failure
                    },
                ) { _, _ ->
                    failTunnelOpen(mode, failure) { ++attempts }
                }
            }
            if (mode == "retry") {
                val pending = error as UrnetworkStartupCleanupException
                assertSame(failure, pending.cause?.cause)
                assertEquals(1, pending.cause?.suppressed?.size)
                pending.pendingCleanup.close()
                pending.pendingCleanup.close()
                assertEquals(2, attempts)
            } else {
                assertSame(failure, error)
                assertEquals(if (mode == "cleanup") 1 else 0, attempts)
            }
            assertFalse(Files.exists(staged.parent))
        }
    }

    private fun failTunnelOpen(mode: String, failure: IOException, attempt: () -> Int): Nothing {
        if (mode == "open") throw failure
        throw WintunStartupCleanupException(failure) {
            if (attempt() == 1 && mode == "retry") throw IOException("busy")
        }
    }

    @Test
    fun `adapter identity check uses an isolated PowerShell environment`(@TempDir root: Path) {
        val process = CommandProcess("OK\n")
        val configurator = WindowsUrnetworkInterfaceConfigurator(root.toString()) { builder ->
            val home = root.resolve("System32/WindowsPowerShell/v1.0")
            assertEquals(home.resolve("powershell.exe").toString(), builder.command().first())
            assertTrue(builder.redirectErrorStream())
            val env = builder.environment()
            assertEquals(
                setOf(
                    "SystemRoot", "WINDIR", "PSHOME", "OZERO_TRUSTED_PS_MODULE_PATH",
                    "OZERO_TUN_ALIAS", "OZERO_TUN_DESCRIPTION"
                ),
                env.keys,
            )
            assertEquals(home.toString(), env["PSHOME"])
            assertEquals(options.name, env["OZERO_TUN_ALIAS"])
            assertEquals("expected", env["OZERO_TUN_DESCRIPTION"])
            process
        }
        configurator.requireExpectedWintunAdapter(options, "expected")
        assertFalse(process.killed)
    }

    @Test
    fun `missing Windows installation and failed interface commands report bounded errors`() {
        val missing = WindowsUrnetworkInterfaceConfigurator(null) { error("Unexpected launch") }
        val error = assertThrows(IOException::class.java) { missing.requireExpectedWintunAdapter(options, "expected") }
        assertEquals("Windows system directory is unavailable", error.message)
        for (output in listOf(null, " \n", "denied\n", "a".repeat(5000))) {
            val process = CommandProcess(output, exit = 1)
            val configurator = WindowsUrnetworkInterfaceConfigurator("root") { process }
            val failure = assertThrows(IOException::class.java) {
                configurator.requireExpectedWintunAdapter(options, "expected")
            }
            val expected = when {
                output == null -> "timed out"
                output.isBlank() -> "failed"
                else -> "failed: " + output.take(4096).trim()
            }
            assertEquals("Windows tunnel interface configuration $expected", failure.message)
            assertEquals(output == null, process.killed)
        }
    }

    private class CommandProcess(private val output: String?, private val exit: Int = 0) : Process() {
        var killed = false
        override fun getOutputStream() = java.io.OutputStream.nullOutputStream()
        override fun getInputStream() = output.orEmpty().byteInputStream()
        override fun getErrorStream() = java.io.InputStream.nullInputStream()
        override fun waitFor() = exit
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(20L, unit.toSeconds(timeout))
            return output != null
        }
        override fun exitValue() = exit
        override fun destroy() {
            killed = true
        }
    }
}
