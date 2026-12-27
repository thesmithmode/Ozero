package ru.ozero.desktop.vpn.windows

import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsTunnelProbeTest {
    private val active = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
    private val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.8.8", null, null, null))
    private val source = InetAddress.getByName("10.89.0.1") as Inet4Address
    private val path = WindowsProbePath(
        "ozero-sbox", 7, 42, source, WindowsDnsOwner(7, "guid", "ozero-sbox"),
        WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList(), ipv4Automatic = false),
    )

    @Test
    fun `only policy probe accepts FakeIP and neither mode accepts reserved targets`() {
        val fake = InetAddress.getByName("198.18.0.7")
        assertTrue(isAllowedWindowsProbeTarget(fake, allowPolicyFakeIp = true))
        assertTrue(!isAllowedWindowsProbeTarget(fake, allowPolicyFakeIp = false))
        for (literal in listOf("192.0.2.1", "203.0.113.1", "240.0.0.1", "2001:db8::1")) {
            assertTrue(!isAllowedWindowsProbeTarget(InetAddress.getByName(literal), allowPolicyFakeIp = true))
        }
        assertTrue(isAllowedWindowsProbeTarget(InetAddress.getByName("8.8.8.8"), allowPolicyFakeIp = false))
    }

    @Test
    fun `expected lease DNS includes both families and rejects replacements`() {
        val dual = WindowsDnsSnapshot(
            listOf("1.1.1.1"), listOf("2606:4700:4700::1111"), ipv4Automatic = false, ipv6Automatic = false,
        )
        val expected = listOf("1.1.1.1", "2606:4700:4700::1111")
        assertTrue(windowsProbeDnsMatches(expected, dual))
        assertTrue(!windowsProbeDnsMatches(expected, dual.copy(ipv6 = listOf("2606:4700:4700::1001"))))
        assertTrue(!windowsProbeDnsMatches(expected, dual.copy(ipv4 = listOf("9.9.9.9"))))
        assertTrue(!windowsProbeDnsMatches(expected, dual.copy(ipv6Automatic = true)))
        assertTrue(!windowsProbeDnsMatches(listOf("dns.example"), dual))
    }

    @Test
    fun `DNS falls back only to the captured next server`() {
        val attempted = mutableListOf<String>()
        val resolved = InetAddress.getByName("8.8.8.8")
        val result = firstWindowsDnsAnswer(listOf("1.1.1.1", "9.9.9.9", "8.8.4.4")) { server ->
            attempted += server
            if (server == "1.1.1.1") error("timeout") else resolved
        }
        assertEquals(resolved, result)
        assertEquals(listOf("1.1.1.1", "9.9.9.9"), attempted)
    }

    private inner class Environment : WindowsTunnelProbeEnvironment {
        var captures = 0
        var firstPath = path
        val routed = mutableListOf<InetAddress>()
        var secondPath: WindowsProbePath? = path
        var secondCounters = WindowsInterfaceCounters(42, 7, 110, 210)
        var routeAllowed = true
        var answer: LinuxPolicyProbeResult? = verified
        var requests = 0
        var stallFirst = false
        var cancelled = false
        override fun capture(): Pair<WindowsProbePath, WindowsInterfaceCounters>? {
            captures++
            return if (captures == 1) {
                firstPath to WindowsInterfaceCounters(42, 7, 100, 200)
            } else {
                secondPath?.let { it to secondCounters }
            }
        }
        override fun route(path: WindowsProbePath, address: InetAddress): Boolean {
            routed += address
            return routeAllowed
        }
        override fun resolve(path: WindowsProbePath, host: String): InetAddress = InetAddress.getByName("8.8.8.8")
        override suspend fun request(path: WindowsProbePath, host: String, address: InetAddress, endpoint: String):
            LinuxPolicyProbeResult? {
            requests++
            if (stallFirst && requests == 1) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            return answer
        }
    }

    @Test
    fun `verified requires the same lease path and actual bidirectional traffic`() = runBlocking {
        val valid = Environment()
        assertEquals(verified, WindowsTunnelProbe(valid).verify(active, "warp"))
        assertEquals(1, valid.requests)
        val cases = listOf<Environment.() -> Unit>(
            { secondPath = null },
            { secondPath = path.copy(interfaceIndex = 8) },
            { secondPath = path.copy(interfaceLuid = 43) },
            { secondPath = path.copy(dns = WindowsDnsSnapshot(listOf("9.9.9.9"), emptyList())) },
            { secondPath = path.copy(dns = WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111"))) },
            { secondCounters = WindowsInterfaceCounters(42, 7, 100, 210) },
            { secondCounters = WindowsInterfaceCounters(42, 7, 110, 200) },
            { routeAllowed = false },
        )
        cases.forEach { change ->
            val environment = Environment().apply(change)
            assertTrue(WindowsTunnelProbe(environment).verify(active, "warp") is LinuxPolicyProbeResult.Unavailable)
        }
    }

    @Test
    fun `dual stack DNS routes are checked on both sides of IPv4 HTTPS`() = runBlocking {
        val dns = WindowsDnsSnapshot(
            listOf("1.1.1.1"), listOf("2606:4700:4700::1111"), ipv4Automatic = false, ipv6Automatic = false,
        )
        val dualPath = path.copy(dns = dns)
        val environment = Environment().apply {
            firstPath = dualPath
            secondPath = dualPath
        }
        assertEquals(verified, WindowsTunnelProbe(environment).verify(active, "warp"))
        assertEquals(2, environment.routed.count { it == InetAddress.getByName("2606:4700:4700::1111") })
    }

    @Test
    fun `fallback cancels a stalled HTTPS request and still verifies the lease and counters`() = runBlocking {
        for (valid in listOf(true, false)) {
            val environment = Environment().apply {
                stallFirst = true
                if (!valid) secondPath = path.copy(interfaceLuid = 43)
            }
            val result = withTimeout(5_000) { WindowsTunnelProbe(environment).verify(active, "warp") }
            if (valid) assertEquals(verified, result) else assertTrue(result is LinuxPolicyProbeResult.Unavailable)
            assertTrue(environment.cancelled)
            assertEquals(2, environment.requests)
            assertEquals(2, environment.captures)
        }
    }

    @Test
    fun `blocked or other engine policy makes no network request`() = runBlocking {
        for (action in listOf(DesktopRoutingAction.BLOCK, DesktopRoutingAction.DIRECT)) {
            val environment = Environment()
            val result = WindowsTunnelProbe(environment).verify(DesktopRoutingPolicy(action, emptyList()), "warp")
            assertTrue(result is LinuxPolicyProbeResult.Unavailable)
            assertEquals(0, environment.requests)
            assertEquals(0, environment.captures)
        }
    }
}
