package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InstalledLinuxVpnLifecycleEnvironmentTest {
    @Test
    fun `installed broker accepts only the packaged helper session for either authorization path`() {
        val helper = "/usr/libexec/ozero/ozero-net-helper"
        val expected = listOf("/usr/libexec/ozero/ozero-auth-agent")
        assertEquals(
            listOf("/usr/bin/pkexec", "--disable-internal-agent", helper, "session"),
            InstalledLinuxVpnLifecycleSmoke.brokerCommand(expected, true, 1000),
        )
        assertEquals(
            listOf("/usr/bin/sudo", "-n", "/usr/bin/env", "PKEXEC_UID=1000", helper, "session"),
            InstalledLinuxVpnLifecycleSmoke.brokerCommand(expected, false, 1000),
        )
        for (authorized in listOf(true, false)) {
            assertEquals(
                expected,
                InstalledLinuxVpnLifecycleSmoke.brokerCommand(
                    expected, authorized, 1000, requireRealPolkitAgent = true,
                ),
            )
        }
        val alternate = listOf("/usr/bin/pkexec", helper, "session")
        for (command in listOf(emptyList(), expected + "extra", alternate, listOf("ozero-auth-agent"))) {
            for (authorized in listOf(true, false)) {
                for (realPolkit in listOf(false, true)) {
                    val failure = assertThrows(IllegalStateException::class.java) {
                        InstalledLinuxVpnLifecycleSmoke.brokerCommand(command, authorized, 1000, realPolkit)
                    }
                    assertEquals(
                        "Installed helper broker did not request the standard authentication agent",
                        failure.message,
                    )
                }
            }
        }
    }

    @Test
    fun `loopback namespace accepts only loopback without destination routes`() {
        InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
            linksExitCode = 0,
            linksOutput = "1: lo: <LOOPBACK,UP> mtu 65536 qdisc noqueue state UNKNOWN mode DEFAULT group default",
            ipv4RouteExitCode = 2,
            ipv6RouteExitCode = 2,
        )
    }

    @Test
    fun `loopback namespace rejects failed inspection malformed links and external interfaces`() {
        assertRejectedNamespace(linksExitCode = 1, links = "")
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = 0,
                linksOutput = "not an ip link record",
                ipv4RouteExitCode = 2,
                ipv6RouteExitCode = 2,
            )
        }
        assertRejectedNamespace(
            linksExitCode = 0,
            links = "1: lo: <LOOPBACK>\n2: eth0: <UP>",
        )
    }

    @Test
    fun `loopback namespace refuses preexisting IPv4 and IPv6 destination routes`() {
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = 0,
                linksOutput = "1: lo: <LOOPBACK>",
                ipv4RouteExitCode = 0,
                ipv6RouteExitCode = 2,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = 0,
                linksOutput = "1: lo: <LOOPBACK>",
                ipv4RouteExitCode = 2,
                ipv6RouteExitCode = 0,
            )
        }
    }

    @Test
    fun `active tunnel resolver requires exactly one Ozero interface`() {
        val links = "1: lo: <LOOPBACK>\n2: eth0: <UP>\n3: ozero123: <POINTOPOINT,UP>"
        assertEquals("ozero123", InstalledLinuxVpnLifecycleSmoke.findActiveTunnelInterface(links))

        listOf(
            "1: lo: <LOOPBACK>\n2: eth0: <UP>",
            "1: lo: <LOOPBACK>\n2: ozero123: <UP>\n3: ozero456: <UP>",
        ).forEach { invalid ->
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.findActiveTunnelInterface(invalid)
            }
        }
    }

    private fun assertRejectedNamespace(
        linksExitCode: Int,
        links: String,
    ) {
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = linksExitCode,
                linksOutput = links,
                ipv4RouteExitCode = 2,
                ipv6RouteExitCode = 2,
            )
        }
    }
}
