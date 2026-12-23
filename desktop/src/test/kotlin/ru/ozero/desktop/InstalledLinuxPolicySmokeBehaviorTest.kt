package ru.ozero.desktop

import java.io.IOException
import java.net.ProtocolException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class InstalledLinuxPolicySmokeBehaviorTest {
    private class Traffic(
        private val blockFirst: Boolean = true,
    ) : InstalledLinuxPolicyGroupsSmoke.GroupTraffic {
        val calls = mutableListOf<String>()
        var fault: String? = null
        var replacement: String? = null
        var failure: Exception? = null

        private fun record(key: String) {
            calls.add(key)
            if (key == fault) failure?.let { throw it }
        }

        override fun route(address: String, device: String) {
            val key = "route:$address:$device"
            record(key)
            check(key != fault) { "Wrong route" }
        }

        override fun query(host: String): String {
            val key = "query:$host"
            record(key)
            if (key == fault && replacement != null) return replacement!!
            return when (host) {
                "direct.ozero.test" -> "203.0.113.9"
                "overlap.ozero.test" -> "198.18.0.1"
                "blocked.ozero.test" -> "198.19.0.2"
                "allowed.ozero.test" -> "198.18.0.3"
                else -> error("Unexpected DNS query: $host")
            }
        }

        override fun request(address: String, host: String): String {
            val key = "request:$address:$host"
            record(key)
            if (key == fault && replacement != null) return replacement!!
            return when {
                host == "direct.ozero.test" && address == "203.0.113.9" -> "policy-direct"
                host == "allowed.ozero.test" && address == "198.18.0.3" -> "policy-allowed"
                host == "overlap.ozero.test" && address == "198.18.0.1" ->
                    if (blockFirst) throw IOException("Blocked") else "policy-overlap"
                host == "blocked.ozero.test" && address == "198.19.0.2" -> throw IOException("Blocked")
                host == address && address == "203.0.113.7" ->
                    if (blockFirst) "policy-ipv4" else throw IOException("Peer stopped")
                host == address && address == "2001:db8::7" && blockFirst -> "policy-ipv6"
                host == address && address == "203.0.113.8" ->
                    if (blockFirst) throw IOException("Blocked") else "policy-ipv4-retry"
                host == address && address == "2001:db8::8" ->
                    if (blockFirst) throw IOException("Blocked") else "policy-ipv6-retry"
                else -> error("Unexpected request: $key")
            }
        }
    }

    @Test
    fun bothOrderingsVerifyRoutesDnsAndTraffic() {
        for (blockFirst in listOf(true, false)) {
            val traffic = Traffic(blockFirst)
            InstalledLinuxPolicyGroupsSmoke.verifyGroups(traffic, blockFirst)
            assertTrue("route:192.0.2.2:lab0" in traffic.calls)
            assertTrue("query:direct.ozero.test" in traffic.calls)
            assertTrue("request:203.0.113.9:direct.ozero.test" in traffic.calls)
            assertEquals(blockFirst, "query:blocked.ozero.test" in traffic.calls)
            assertTrue("request:198.18.0.1:overlap.ozero.test" in traffic.calls)
        }
    }

    @Test
    fun wrongRoutesDnsAndSuccessfulBlockedRequestsFailVerification() {
        val cases = listOf(
            "route:203.0.113.7:@TUN@" to null,
            "query:direct.ozero.test" to "198.18.0.1",
            "query:overlap.ozero.test" to "203.0.113.10",
            "request:198.18.0.1:overlap.ozero.test" to "unexpected-success",
            "request:203.0.113.7:203.0.113.7" to "wrong-marker",
        )
        for ((key, replacement) in cases) {
            val traffic = Traffic().apply {
                fault = key.replace("@TUN@", RoutePlan.SINGBOX_LINUX_INTERFACE)
                this.replacement = replacement
            }
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyGroupsSmoke.verifyGroups(traffic, true)
            }
            assertTrue(traffic.fault in traffic.calls)
        }
    }

    @Test
    fun incompleteBlockedResponseIsNotAcceptedAsRefusal() {
        val traffic = Traffic().apply {
            fault = "request:198.18.0.1:overlap.ozero.test"
            failure = ProtocolException("truncated")
        }
        val error = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyGroupsSmoke.verifyGroups(traffic, true)
        }
        assertTrue(error.cause is ProtocolException)
        assertTrue(traffic.fault in traffic.calls)
    }

    @Test
    fun policySessionChecksDnsRoutesMarkersAndUpstreamLoss() {
        val routes = mutableListOf<String>()
        val requests = mutableListOf<String>()
        val dependencies = object : InstalledLinuxVpnLifecycleSmoke.RunDependencies {
            override val osName = "Linux"
            override val helperAvailable = true
            override fun ip(vararg arguments: String): InstalledLinuxVpnLifecycleSmoke.CommandResult {
                val address = arguments.last()
                routes.add(address)
                val device = if (address == "192.0.2.2") "lab0" else RoutePlan.SINGBOX_LINUX_INTERFACE
                return InstalledLinuxVpnLifecycleSmoke.CommandResult(0, "dev $device")
            }
            override fun pkexecAuthorizationAvailable() = false
            override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): Nothing =
                error("Unexpected session")
        }
        InstalledLinuxPolicyTunSmoke.verifySession(
            dependencies,
            query = { "198.18.0.1" },
            resolve = { listOf("198.18.0.1") },
            request = { address, _ ->
                requests.add(address)
                when (address) {
                    "203.0.113.7" -> if (requests.count { it == address } == 1) "policy-ipv4" else throw IOException()
                    "2001:db8::7" -> "policy-ipv6"
                    "198.18.0.1" -> "policy-domain"
                    else -> error("Unexpected request")
                }
            },
            connect = { _, _ -> throw java.net.ConnectException() },
        )
        assertEquals(2, routes.count { it == "192.0.2.2" })
        assertEquals(listOf("203.0.113.7", "2001:db8::7", "198.18.0.1", "203.0.113.7"), requests)
    }

    @Test
    fun policySessionRejectsWrongDnsAndSuccessfulTrafficAfterPeerLoss() {
        for (fault in listOf("dns", "marker", "peer", "bypass", "truncated")) {
            var ipv4Requests = 0
            val dependencies = object : InstalledLinuxVpnLifecycleSmoke.RunDependencies {
                override val osName = "Linux"
                override val helperAvailable = true
                override fun ip(vararg arguments: String): InstalledLinuxVpnLifecycleSmoke.CommandResult {
                    val device = if (arguments.last() == "192.0.2.2") "lab0" else RoutePlan.SINGBOX_LINUX_INTERFACE
                    return InstalledLinuxVpnLifecycleSmoke.CommandResult(0, "dev $device")
                }
                override fun pkexecAuthorizationAvailable() = false
                override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): Nothing =
                    error("Unexpected session")
            }
            assertThrows(IllegalStateException::class.java, fault) {
                InstalledLinuxPolicyTunSmoke.verifySession(
                    dependencies,
                    query = { "198.18.0.1" },
                    resolve = { if (fault == "dns") emptyList() else listOf("198.18.0.1") },
                    request = { address, _ ->
                        when (address) {
                            "203.0.113.7" -> {
                                ipv4Requests++
                                if (ipv4Requests == 1) {
                                    if (fault == "marker") "wrong" else "policy-ipv4"
                                } else {
                                    when (fault) {
                                        "bypass" -> "unexpected"
                                        "truncated" -> throw ProtocolException("truncated")
                                        else -> throw IOException()
                                    }
                                }
                            }
                            "2001:db8::7" -> "policy-ipv6"
                            "198.18.0.1" -> "policy-domain"
                            else -> error("Unexpected address")
                        }
                    },
                    connect = { _, _ ->
                        if (fault != "peer") throw java.net.ConnectException()
                    },
                )
            }
            assertEquals(if (fault in listOf("bypass", "truncated")) 2 else if (fault == "dns") 0 else 1, ipv4Requests)
        }
    }

}
