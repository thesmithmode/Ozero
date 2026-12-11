package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Covers parser boundaries without invoking ip, pkexec, or a VPN process. */
class InstalledLinuxVpnLifecycleParserEdgeMatrixTest {
    @Test
    fun `namespace parser ignores blank rows but preserves interface order and rejects duplicate loopback`() {
        InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
            linksExitCode = 0,
            linksOutput = "\n1: lo: <LOOPBACK,UP>\n\n",
            ipv4RouteExitCode = 2,
            ipv6RouteExitCode = 2,
        )

        val duplicateLoopback = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = 0,
                linksOutput = "1: lo: <LOOPBACK>\n2: lo: <LOOPBACK>",
                ipv4RouteExitCode = 2,
                ipv6RouteExitCode = 2,
            )
        }
        org.junit.jupiter.api.Assertions.assertTrue(
            duplicateLoopback.message.orEmpty().contains("loopback-only namespace"),
        )
    }

    @Test
    fun `active tunnel parser ignores unrelated malformed lines and accepts suffixed interface names`() {
        assertEquals(
            "ozero0",
            InstalledLinuxVpnLifecycleSmoke.findActiveTunnelInterface(
                "malformed link row\n1: lo: <LOOPBACK>\n12: ozero0@if12: <POINTOPOINT,UP>",
            ),
        )
    }

    @Test
    fun `active tunnel parser rejects more than one Ozero candidate`() {
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.findActiveTunnelInterface(
                "1: lo: <LOOPBACK>\n2: ozero: <DOWN>\n3: ozero-backup: <DOWN>",
            )
        }
    }

    @Test
    fun `active tunnel candidate matrix distinguishes exact lo and malformed records`() {
        val inputs = listOf(
            "1: lo: <LOOPBACK>\n2: ozero-test: <UP>" to "ozero-test",
            "1: lo: <LOOPBACK>\n2: lo0: <UP>\n3: ozero9@if3: <UP>" to "ozero9",
            "not an interface\n1: lo: <LOOPBACK>\n2: ozero0: <DOWN>" to "ozero0",
        )
        inputs.forEach { (links, expected) ->
            assertEquals(expected, InstalledLinuxVpnLifecycleSmoke.findActiveTunnelInterface(links))
        }

        listOf(
            "1: lo: <LOOPBACK>\n2: lo: <LOOPBACK>\n3: eth0: <UP>",
            "1: lo: <LOOPBACK>\n2: ozero: <UP>\n3: ozero2: <UP>",
        ).forEach { links ->
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                    linksExitCode = 0,
                    linksOutput = links,
                    ipv4RouteExitCode = 2,
                    ipv6RouteExitCode = 2,
                )
            }
            assertTrue(failure.message.orEmpty().contains("loopback-only namespace"))
        }
    }
}
