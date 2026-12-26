package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.net.InetAddress
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator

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
    fun `Windows service packet channel and privileged lease have separate lifetimes`() {
        val events = mutableListOf<String>()
        val device = object : PacketTunnelDevice {
            override val name = options.name
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                events += "data"
            }
        }
        val lease = AutoCloseable { events += "service" }
        val tunnel = UrnetworkDesktopHostAdapter.openWindowsTunnel {
            UrnetworkWindowsServiceTunnel(device, lease)
        }
        assertEquals(options.name, tunnel.name)
        tunnel.close()
        assertEquals(listOf("data"), events)
        assertSame(lease, tunnel.platformLease)
        tunnel.platformLease!!.close()
        assertEquals(listOf("data", "service"), events)
    }

    @Test
    fun `Windows service startup failure retains the exact pending cleanup`() {
        var closed = 0
        val pending = AutoCloseable { closed++ }
        val original = RouteConfigurationException("service unavailable", pendingCleanup = pending)
        val failure = assertThrows(RouteConfigurationException::class.java) {
            UrnetworkDesktopHostAdapter.openWindowsTunnel { throw original }
        }
        assertSame(original, failure)
        assertSame(pending, failure.pendingCleanup)
        failure.pendingCleanup!!.close()
        assertEquals(1, closed)
    }

    @Test
    fun `failed data close can be retried while service lease remains owned`() {
        var closes = 0
        var leaseCloses = 0
        val device = object : PacketTunnelDevice {
            override val name = options.name
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                closes++
                if (closes == 1) throw IOException("busy")
            }
        }
        val tunnel = UrnetworkDesktopHostAdapter.openWindowsTunnel {
            UrnetworkWindowsServiceTunnel(device, AutoCloseable { leaseCloses++ })
        }
        assertThrows(IOException::class.java) { tunnel.close() }
        assertEquals(0, leaseCloses)
        tunnel.close()
        tunnel.platformLease!!.close()
        assertEquals(2, closes)
        assertEquals(1, leaseCloses)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows route startup failure closes packet channel before its service lease`() {
        val previous = System.getProperty("os.name")
        val events = mutableListOf<String>()
        val cause = IllegalStateException("route planning failed")
        val device = object : PacketTunnelDevice {
            override val name = "OzeroUrnet"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                events += "data"
            }
        }
        try {
            System.setProperty("os.name", "Windows 11")
            val adapter = UrnetworkDesktopHostAdapter(
                storageDirectory = Path.of("fixture"),
                appVersion = "fixture",
                routeConfigurator = object : RouteConfigurator {
                    override fun activate(plan: ru.ozero.desktop.vpn.routing.RoutePlan): AutoCloseable =
                        error("Route activation must not run")
                },
                tunnelFactory = UrnetworkTunnelFactory {
                    ManagedUrnetworkTunnel(device, platformLease = AutoCloseable { events += "service" })
                },
                routePlanFactory = { _, _ -> throw cause },
            )
            assertSame(cause, assertThrows(IllegalStateException::class.java) { adapter.start(true) })
            assertEquals(listOf("data", "service"), events)
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `adapter identity check uses an isolated PowerShell environment`(@TempDir root: Path) {
        val process = CommandProcess("OK\n")
        val configurator = WindowsUrnetworkInterfaceConfigurator(root.toString()) { builder ->
            val home = root.resolve("System32/WindowsPowerShell/v1.0")
            assertEquals(home.resolve("powershell.exe").toString(), builder.command().first())
            assertTrue(builder.redirectErrorStream())
            val encoded = builder.command().last()
            val script = String(java.util.Base64.getDecoder().decode(encoded), Charsets.UTF_16LE)
            assertTrue("\u0024ProgressPreference='SilentlyContinue'" in script)
            assertTrue("\u0024ErrorActionPreference='Stop'" in script)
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
