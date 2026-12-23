package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class InstalledLinuxPolicyGroupsScenarioTest {
    @Test
    fun `each successful response must contain the expected marker`() {
        val markers = mapOf(
            true to listOf("policy-direct", "policy-ipv4", "policy-ipv6", "policy-allowed"),
            false to listOf("policy-direct", "policy-ipv4-retry", "policy-ipv6-retry", "policy-overlap"),
        )
        for ((blockFirst, expected) in markers) {
            for (marker in expected) {
                val traffic = Traffic(blockFirst)
                var corrupted = false
                val broken = object : InstalledLinuxPolicyGroupsSmoke.GroupTraffic by traffic {
                    override fun request(address: String, host: String): String {
                        val response = traffic.request(address, host)
                        if (response != marker) return response
                        corrupted = true
                        return "incorrect-marker"
                    }
                }
                assertThrows(IllegalStateException::class.java) {
                    InstalledLinuxPolicyGroupsSmoke.verifyGroups(broken, blockFirst)
                }
                assertTrue(corrupted)
            }
        }
    }

    @Test
    fun `both group orders require their corresponding traffic and shutdown checks`() {
        for (blockFirst in listOf(true, false)) {
            val traffic = Traffic(blockFirst)
            InstalledLinuxPolicyGroupsSmoke.verifyGroups(traffic, blockFirst)
            assertEquals(if (blockFirst) 1 else 2, traffic.routes.count { it == "203.0.113.7" })
            assertEquals(if (blockFirst) 4 else 1, traffic.blockedRequests)
        }
    }

    @Test
    fun `fake DNS must stay in the IPv4 benchmark range for each group order`() {
        for (blockFirst in listOf(true, false)) {
            for (answer in listOf("197.18.0.1", "198.17.0.1", "198.20.0.1", "2001:db8::1")) {
                val traffic = Traffic(blockFirst, overlapAnswer = answer)
                assertThrows(IllegalStateException::class.java) {
                    InstalledLinuxPolicyGroupsSmoke.verifyGroups(traffic, blockFirst)
                }
                assertEquals(0, traffic.blockedRequests)
            }
        }
    }

    private class Traffic(
        private val blockFirst: Boolean,
        private val overlapAnswer: String = "198.18.0.1",
    ) : InstalledLinuxPolicyGroupsSmoke.GroupTraffic {
        val routes = mutableListOf<String>()
        var blockedRequests = 0

        override fun route(address: String, device: String) {
            routes += address
            assertEquals(if (address == "192.0.2.2") "lab0" else RoutePlan.SINGBOX_LINUX_INTERFACE, device)
        }

        override fun query(host: String): String = when (host) {
            "direct.ozero.test" -> "203.0.113.9"
            "overlap.ozero.test" -> overlapAnswer
            else -> "198.19.0.1"
        }

        override fun request(address: String, host: String): String = when {
            host == "direct.ozero.test" -> "policy-direct"
            blockFirst && host == "allowed.ozero.test" -> "policy-allowed"
            blockFirst && address == "203.0.113.7" -> "policy-ipv4"
            blockFirst && address == "2001:db8::7" -> "policy-ipv6"
            !blockFirst && address == "203.0.113.8" -> "policy-ipv4-retry"
            !blockFirst && address == "2001:db8::8" -> "policy-ipv6-retry"
            !blockFirst && host == "overlap.ozero.test" -> "policy-overlap"
            else -> {
                blockedRequests++
                throw IOException("controlled refusal")
            }
        }
    }
}
