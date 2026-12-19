package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.engines.urnetwork.WindowsUrnetworkInterfaceConfigurator
import ru.ozero.desktop.vpn.core.TunnelOptions
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class SingboxPolicyDeviceBoundaryTest {
    private val dll = Path.of("fixture", "wintun.dll")
    private val options = TunnelOptions(
        name = "OzeroPolicy",
        addresses = listOf("10.88.0.2/32"),
        mtu = 1420,
    )

    @Test
    fun `Windows policy device checks identity and restores owned settings before releasing the adapter`() {
        val events = mutableListOf<String>()
        val configurator = WindowsUrnetworkInterfaceConfigurator { _, env ->
            assertEquals(options.name, env["OZERO_TUN_ALIAS"])
            when {
                "OZERO_TUN_DESCRIPTION" in env -> {
                    events += "identity " + env.getValue("OZERO_TUN_DESCRIPTION")
                    "OK"
                }
                "OZERO_TUN_PREFIX" in env -> {
                    events += "add " + env.getValue("OZERO_TUN_ADDRESS")
                    "ADDED"
                }
                "OZERO_TUN_ADDRESS" in env -> {
                    events += "remove " + env.getValue("OZERO_TUN_ADDRESS")
                    "OK"
                }
                "OZERO_TUN_MTU" in env -> {
                    events += "mtu " + env.getValue("OZERO_TUN_MTU")
                    "OK"
                }
                else -> "1500"
            }
        }
        val lease = SingboxPolicyTunRunner.openWindowsDevice(dll, options, configurator) { path, name, type ->
            assertEquals(dll, path)
            assertEquals(options.name, name)
            events += "open $type"
            AutoCloseable { events += "close" }
        }
        lease.close()
        lease.close()
        assertEquals(
            listOf(
                "open sing-tun", "identity sing-tun", "add 10.88.0.2", "mtu 1420", "mtu 1420",
                "remove 10.88.0.2", "mtu 1500", "mtu 1500", "close",
            ),
            events,
        )
    }

    @Test
    fun `failed adapter identity check preserves the lease only when rollback fails`() {
        for (retry in listOf(false, true)) {
            val identityFailure = IOException("wrong device")
            val closeFailure = IOException("busy")
            var attempts = 0
            val configurator = WindowsUrnetworkInterfaceConfigurator { _, env ->
                assertEquals("sing-tun", env["OZERO_TUN_DESCRIPTION"])
                throw identityFailure
            }
            val failure = assertThrows(Exception::class.java) {
                SingboxPolicyTunRunner.openWindowsDevice(dll, options, configurator) { _, _, _ ->
                    AutoCloseable {
                        if (++attempts == 1 && retry) throw closeFailure
                    }
                }
            }
            assertEquals(1, attempts)
            if (retry) {
                assertSame(identityFailure, failure.cause)
                assertSame(closeFailure, identityFailure.suppressed.single())
                val cleanup = requireNotNull((failure as RouteConfigurationException).pendingCleanup)
                cleanup.close()
                cleanup.close()
                assertEquals(2, attempts)
            } else {
                assertSame(identityFailure, failure)
            }
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `non Linux configuration probe matches live loopback by interface name and display name`() {
        val loopback = checkNotNull(NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()))
        withRoutingHost("Windows 11") {
            assertTrue(PlatformPolicyTunInterfaceProbe.isConfigured(loopback.name))
            loopback.displayName?.let { assertTrue(PlatformPolicyTunInterfaceProbe.isConfigured(it)) }
        }
    }

    @Test
    fun `absent interface is neither ready nor configured`() {
        val missing = "ozero-missing-device-name-exceeding-linux-limit"
        assertFalse(PlatformPolicyTunInterfaceProbe.isReady(missing))
        assertFalse(PlatformPolicyTunInterfaceProbe.isConfigured(missing))
    }
}
