package ru.ozero.desktop.engines.urnetwork

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UrnetworkNetworkCostTest {
    private val eth = NetworkCostInterface("eth0", 1, true, false)
    private val wifi = NetworkCostInterface("wlan0", 2, true, false)
    private val tunnel = NetworkCostInterface("ozero0", 3, true, false)
    private val virtual = NetworkCostInterface("tun0", 4, true, false)

    @Test
    fun linuxChecksEveryPhysicalDeviceAndIgnoresOwnTunnel() {
        var devices = listOf(eth, wifi, tunnel)
        var secondCost = "u 4"
        val calls = mutableListOf<List<String>>()
        val probe = LinuxNetworkCost(
            interfaces = { devices },
            physical = { it == "eth0" || it == "wlan0" },
            command = { command ->
                calls += command
                when {
                    "GetDeviceByIpIface" in command -> if (command.last() == "eth0") {
                        "o \"/org/freedesktop/NetworkManager/Devices/1\""
                    } else {
                        "o \"/org/freedesktop/NetworkManager/Devices/2\""
                    }
                    "/org/freedesktop/NetworkManager/Devices/1" in command -> "u 2"
                    else -> secondCost
                }
            },
            busctl = "/trusted/busctl",
        )
        assertTrue(probe.unmetered())
        assertEquals(2, calls.count { "GetDeviceByIpIface" in it })
        for (cost in listOf("u 0", "u 1", "u 3", "u 5", "u 2 extra", "")) {
            secondCost = cost
            assertFalse(probe.unmetered())
        }
        secondCost = "u 2"
        devices = listOf(eth, virtual)
        assertFalse(probe.unmetered())
        devices = listOf(tunnel)
        assertFalse(probe.unmetered())
        devices = emptyList()
        assertFalse(probe.unmetered())
    }

    @Test
    fun windowsRequiresUnrestrictedCostForEachActivePhysicalAdapter() {
        val id1 = listOf(1.toByte())
        val id2 = listOf(2.toByte())
        var devices = listOf(eth, wifi, tunnel)
        var secondCost: List<Int>? = listOf(1)
        var reads = 0
        val probe = WindowsNetworkCost(
            interfaces = { devices },
            adapter = { index ->
                when (index) {
                    1 -> WindowsNetworkAdapter("Ethernet", id1, true)
                    2 -> WindowsNetworkAdapter("Wi-Fi", id2, true)
                    3 -> WindowsNetworkAdapter("Ozero", listOf(3.toByte()), false)
                    4 -> WindowsNetworkAdapter("Other VPN", listOf(4.toByte()), false)
                    else -> null
                }
            },
            costs = { ids ->
                reads++
                assertEquals(setOf(id1, id2), ids)
                buildMap {
                    put(id1, listOf(1))
                    secondCost?.let { put(id2, it) }
                }
            },
        )
        assertTrue(probe.unmetered())
        assertEquals(1, reads)
        for (cost in listOf(null, emptyList(), listOf(0), listOf(2), listOf(1, 0x10001))) {
            secondCost = cost
            assertFalse(probe.unmetered())
        }
        devices = listOf(eth, virtual)
        assertFalse(probe.unmetered())
        devices = listOf(tunnel)
        assertFalse(probe.unmetered())
    }

    @Test
    fun linuxOnlyUsesTheActivePhysicalInterfaceEvenWhenItsNameStartsWithOzero() {
        val namedWifi = NetworkCostInterface("ozero-wifi", 7, active = true, loopback = false)
        val local = NetworkCostInterface("lo", 1, active = true, loopback = true)
        val unplugged = eth.copy(active = false)
        var devices = listOf(local, unplugged, tunnel)
        val lookups = mutableListOf<String>()
        var observedCost = "u 1"
        val probe = LinuxNetworkCost(
            interfaces = { devices },
            physical = { it == namedWifi.name || it == eth.name },
            command = { args ->
                if ("GetDeviceByIpIface" in args) {
                    lookups += args.last()
                    "o \"/org/freedesktop/NetworkManager/Devices/7\""
                } else {
                    observedCost
                }
            },
        )

        assertFalse(probe.unmetered())
        assertTrue(lookups.isEmpty())
        devices = devices + namedWifi
        assertFalse(probe.unmetered())
        observedCost = "u 2"
        assertTrue(probe.unmetered())
        devices = devices - namedWifi
        assertFalse(probe.unmetered())
        assertEquals(listOf(namedWifi.name, namedWifi.name), lookups)
    }

    @Test
    fun windowsHotplugRequiresTheAdapterToResolveBeforeUsingItsCost() {
        val id = listOf(7.toByte())
        val namedWifi = wifi.copy(name = "Ozero Wi-Fi")
        val local = NetworkCostInterface("Loopback", 1, active = true, loopback = true)
        var devices = listOf(local, eth.copy(active = false), namedWifi, tunnel)
        var indexedAdapter: WindowsNetworkAdapter? = WindowsNetworkAdapter(namedWifi.name, id, physical = true)
        var costReads = 0
        val probe = WindowsNetworkCost(
            interfaces = { devices },
            adapter = { index ->
                when (index) {
                    namedWifi.index -> indexedAdapter
                    tunnel.index -> WindowsNetworkAdapter("Ozero", listOf(3.toByte()), physical = false)
                    else -> error("An inactive or loopback adapter should not be queried")
                }
            },
            costs = { requested ->
                assertEquals(setOf(id), requested)
                costReads++
                mapOf(id to listOf(1))
            },
        )

        assertTrue(probe.unmetered())
        indexedAdapter = null
        assertFalse(probe.unmetered())
        devices = devices - namedWifi
        assertFalse(probe.unmetered())
        assertEquals(1, costReads)
    }
}
