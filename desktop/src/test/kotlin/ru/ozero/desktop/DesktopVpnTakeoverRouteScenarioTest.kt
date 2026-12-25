package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnTakeoverRouteScenarioTest {
    private val karing = DesktopVpnRouteOwner("tun0", "tun0")
    private val wireguard = DesktopVpnRouteOwner("wg0", "wg0")

    @Test
    fun `preflight does not assume ownership from tunnel name`() {
        for (name in listOf("ozero0", "ozero-fptn", "ozeroabcdef123", "ozerocustom")) {
            val rows = """[{"name":"$name","description":"VPN","family":"IPv4","prefix":"0.0.0.0/0"}]"""
            val expected = setOf(DesktopVpnRouteOwner(name, "VPN"))
            assertEquals(expected, DesktopVpnRoutes.windows(ignoreKnownInterfaces = false) { rows })
            if (name == "ozerocustom") assertEquals(expected, DesktopVpnRoutes.windows { rows })
        }
        val owner = DesktopVpnRouteOwner("ozero0", "ozero0", 8)
        val found = DesktopVpnRoutes.linux(ignoreKnownInterfaces = false) { command ->
            when (command) {
                listOf("ip", "-j", "-d", "link", "show") ->
                    """[{"ifname":"ozero0","ifindex":8,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                listOf("ip", "-j", "-4", "route", "show", "table", "all") ->
                    """[{"dst":"default","dev":"ozero0"}]"""
                listOf("ip", "-j", "-6", "route", "show", "table", "all"),
                listOf("ip", "-j", "-4", "rule", "show"),
                -> "[]"
                else -> """[{"dev":"ozero0"}]"""
            }
        }
        assertEquals(setOf(owner), found)
    }

    private fun linux(
        ipv4: String,
        ipv6: String = "[]",
        lookup: (String) -> String,
    ): Set<DesktopVpnRouteOwner> = DesktopVpnRoutes.linux { command ->
        when (command) {
            listOf("ip", "-j", "-d", "link", "show") ->
                """[
                {"ifname":"ozero0","flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                {"ifname":"tun0","flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                {"ifname":"wg0","flags":["UP"],"linkinfo":{"info_kind":"wireguard"}},
                {"ifname":"tun1","flags":[],"linkinfo":{"info_kind":"tun"}},
                {"ifname":"eth0","flags":["UP"],"linkinfo":{"info_kind":"ether"}}
            ]"""
            listOf("ip", "-j", "-4", "route", "show", "table", "all") -> ipv4
            listOf("ip", "-j", "-6", "route", "show", "table", "all") -> ipv6
            listOf("ip", "-j", "-4", "rule", "show"),
            listOf("ip", "-j", "-6", "rule", "show"),
            -> "[]"
            else -> {
                require(command.take(2) == listOf("ip", "-j") && command[3] == "route" && command[4] == "get")
                lookup(command.last())
            }
        }
    }

    @Test
    fun policyRouteCaptureRequiresTwoCompleteObservations() {
        val detector = DesktopVpnTakeoverDetector()
        val before = linux(
            """[{"dst":"default","dev":"ozero0","table":1000},
                {"dst":"10.0.0.0/8","dev":"wg0"},
                {"dst":"default","dev":"tun1"},
                {"dst":"default","dev":"eth0"}]""",
        ) { error("No external default route to inspect") }
        assertNull(detector.observe(before))
        assertFalse(detector.needsConfirmation)

        val after = linux(
            """[{"dst":"default","dev":"ozero0","table":1000},
                {"dst":"default","dev":"tun0","table":2022},
                {"dst":"10.0.0.0/8","dev":"wg0"}]""",
        ) { """[{"dev":"tun0","table":2022}]""" }
        assertEquals(setOf(karing), after)
        assertNull(detector.observe(after))
        assertEquals(karing, detector.observe(after))
    }

    @Test
    fun `complete address ranges can use smaller or mixed prefixes`() {
        val cases = listOf(
            setOf("0.0.0.0/2", "64.0.0.0/2", "128.0.0.0/2", "192.0.0.0/2") to true,
            setOf("0.0.0.0/1", "128.0.0.0/2", "192.0.0.0/2") to true,
            setOf("::/2", "4000::/2", "8000::/2", "c000::/2") to true,
            setOf("::/2", "4000::/2", "c000::/2") to false,
            setOf("0.0.0.0/2", "64.0.0.0/2", "128.0.0.0/2") to false,
            setOf("example.com/0", "300.0.0.0/0", ":::/0") to false,
        )
        for ((prefixes, expected) in cases) {
            assertEquals(expected, DesktopVpnRoutes.coversDefault(prefixes), prefixes.toString())
        }
        val rows = """[{"dst":"0.0.0.0/2","dev":"wg0"},
            {"dst":"64.0.0.0/2","dev":"wg0"}, {"dst":"128.0.0.0/2","dev":"wg0"},
            {"dst":"192.0.0.0/2","dev":"wg0"}]"""
        assertEquals(setOf(wireguard), linux(rows) { """[{"dev":"wg0"}]""" })
        val windowsRows = """[{"name":"VPN","description":"Wintun","family":"IPv4","prefix":"0.0.0.0/2"},
            {"name":"VPN","description":"Wintun","family":"IPv4","prefix":"64.0.0.0/2"},
            {"name":"VPN","description":"Wintun","family":"IPv4","prefix":"128.0.0.0/2"},
            {"name":"VPN","description":"Wintun","family":"IPv4","prefix":"192.0.0.0/2"}]"""
        assertEquals(setOf(DesktopVpnRouteOwner("VPN", "Wintun")), DesktopVpnRoutes.windows { windowsRows })
    }

    @Test
    fun splitRoutingIdentifiesTheTunnelAndFailedLookupsBreakConfirmation() {
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(emptySet())
        val routes = """[{"dst":"0.0.0.0/1","dev":"wg0","table":51820},
                          {"dst":"128.0.0.0/1","dev":"wg0","table":51820}]"""
        val captured = linux(routes) { """[{"dev":"wg0"}]""" }
        assertEquals(setOf(wireguard), captured)
        assertNull(detector.observe(captured))
        val split = linux(routes) { address ->
            if (address == "1.1.1.1") """[{"dev":"wg0"}]""" else """[{"dev":"eth0"}]"""
        }
        assertEquals(setOf(wireguard), split)
        assertEquals(wireguard, detector.observe(split))
        val afterFailure = DesktopVpnTakeoverDetector()
        afterFailure.observe(emptySet())
        assertNull(afterFailure.observe(captured))
        assertThrows(IllegalArgumentException::class.java) {
            linux(routes) { "[]" }
        }
        assertNull(afterFailure.observe(null))
        assertNull(afterFailure.observe(captured))
        assertEquals(wireguard, afterFailure.observe(captured))
    }

    @Test
    fun windowsIpv6TakeoverIgnoresOzeroAndPartialRoutes() {
        fun snapshot(rows: String) = DesktopVpnRoutes.windows { rows }
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(
            snapshot("""[{"name":"Ozero","description":"Wintun","family":"IPv4","prefix":"0.0.0.0/0"}]"""),
        )
        val partial = snapshot(
            """[{"name":"Karing","description":"Karing Tunnel","family":"IPv6","prefix":"::/1"}]""",
        )
        assertNull(detector.observe(partial))
        val full = snapshot(
            """[{"name":"Karing","description":"Karing Tunnel","family":"IPv6","prefix":"::/1"},
                {"name":"Karing","description":"Karing Tunnel","family":"IPv6","prefix":"8000::/1"}]""",
        )
        assertNull(detector.observe(full))
        assertEquals(DesktopVpnRouteOwner("Karing", "Karing Tunnel"), detector.observe(full))
    }

    @Test
    fun baselineOwnerCanRecaptureOnlyAfterConfirmedRelease() {
        val detector = DesktopVpnTakeoverDetector()
        val captured = setOf(karing)
        assertNull(detector.observe(captured))

        // A single missing or failed snapshot cannot release the baseline owner.
        assertNull(detector.observe(emptySet()))
        assertTrue(detector.needsConfirmation)
        assertNull(detector.observe(null))
        assertFalse(detector.needsConfirmation)
        assertNull(detector.observe(emptySet()))
        assertNull(detector.observe(captured))
        assertFalse(detector.needsConfirmation)

        // Two successful empty snapshots establish release. Recapture also needs two.
        assertNull(detector.observe(emptySet()))
        assertTrue(detector.needsConfirmation)
        assertNull(detector.observe(emptySet()))
        assertFalse(detector.needsConfirmation)
        assertNull(detector.observe(captured))
        assertTrue(detector.needsConfirmation)
        assertNull(detector.observe(null))
        assertNull(detector.observe(captured))
        assertEquals(karing, detector.observe(captured))
    }

    @Test
    fun baselineOwnersReleaseIndependently() {
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(setOf(karing, wireguard))
        assertNull(detector.observe(setOf(wireguard)))
        assertNull(detector.observe(setOf(wireguard)))
        assertNull(detector.observe(setOf(karing, wireguard)))
        assertEquals(karing, detector.observe(setOf(karing, wireguard)))
    }

    @Test
    fun replacementDuringConfirmationNeedsItsOwnSecondObservation() {
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(emptySet())
        assertNull(detector.observe(setOf(karing)))
        assertTrue(detector.needsConfirmation)
        assertNull(detector.observe(setOf(wireguard)))
        assertTrue(detector.needsConfirmation)
        assertEquals(wireguard, detector.observe(setOf(wireguard)))
    }
}
