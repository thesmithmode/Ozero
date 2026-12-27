package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.routing.RoutePlan

class InstalledLinuxHandoverTrafficMatrixTest {
    private class Lab(
        private val wrongRequest: Int = 0,
        private val failedWitness: Int = 0,
    ) : InstalledLinuxHandoverPorts {
        private val foreign = DesktopVpnRouteOwner("foreign0", "karing", 7)
        var owner: DesktopVpnRouteOwner? = foreign
        var active = false
        var current = true
        var requestCount = 0
        var stops = 0
        var yields = 0
        var starts = 0
        val witnesses = mutableListOf<String>()

        private fun witness(name: String) {
            witnesses += name
            check(witnesses.size != failedWitness) { "Failed witness: $name" }
        }

        override val handover = KaringHandover(
            linuxPreflight = { owner?.takeIf { it == foreign } },
            snapshot = ::snapshot,
            send = ::send,
            windows = { false },
            pause = {},
        )

        override suspend fun connect(): DesktopEngineStartOutcome {
            check(owner == null && !active)
            starts++
            active = true
            return DesktopEngineStartOutcome.Started
        }

        override fun disconnect(): Boolean {
            check(active && current)
            stops++
            active = false
            return true
        }

        override fun stopped() = !active
        override fun currentOwner() = active && current
        override fun snapshot(): Set<DesktopVpnRouteOwner> = owner?.let(::setOf) ?: emptySet()

        override fun send(connect: Boolean): Boolean {
            check(!connect) { "Unexpected Karing start command" }
            check(owner == foreign)
            owner = null
            return true
        }

        override fun simulateTakeover(): Boolean {
            check(owner == null)
            owner = foreign
            return true
        }

        override fun markYield() {
            yields++
        }

        override fun route(address: String, device: String) {
            witness("route:$address")
            val actual = when {
                address == "192.0.2.2" -> "lab0"
                owner == foreign -> "foreign0"
                active -> RoutePlan.SINGBOX_LINUX_INTERFACE
                else -> "lab0"
            }
            check(device == actual)
        }

        override fun request(address: String): String {
            requestCount++
            if (requestCount == wrongRequest) return "incorrect"
            return when {
                owner == foreign -> "foreign"
                active && address == InstalledLinuxVpnHandoverSmoke.SPLIT -> "split"
                active -> "ozero"
                else -> "uplink"
            }
        }

        override fun policyUnchanged(): Boolean {
            witness("policy")
            return true
        }

        override fun verifyDns() {
            witness("dns")
            check(active)
        }

        override fun verifyIpv6Uplink() {
            witness("ipv6-uplink")
            check(!active)
        }

        override fun verifyIpv6Blocked() {
            witness("ipv6-blocked")
            check(active)
        }
        override fun stage(name: String) {
            if (name == "traffic-dns-split") check(active)
        }
        override suspend fun pause(millis: Long) = Unit
    }

    @Test
    fun `every traffic witness is required in both handover cycles`() {
        val success = Lab(0)
        runBlocking { InstalledLinuxHandoverScenario(success).runScenarios() }
        assertEquals(11, success.requestCount)
        assertEquals(2, success.starts)
        assertEquals(2, success.stops)
        assertEquals(1, success.yields)
        for (request in 1..success.requestCount) {
            val lab = Lab(request)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(lab).runScenarios() }
            }
            assertEquals(request, lab.requestCount)
            assertFalse(lab.active)
            assertEquals(lab.starts, lab.stops)
        }
    }

    @Test
    fun `every route DNS IPv6 and policy witness is required before proceeding`() {
        val success = Lab()
        runBlocking { InstalledLinuxHandoverScenario(success).runScenarios() }
        for ((index, witness) in success.witnesses.withIndex()) {
            val lab = Lab(failedWitness = index + 1)
            val failure = assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(lab).runScenarios() }
            }
            assertEquals("Failed witness: $witness", failure.message)
            assertEquals(index + 1, lab.witnesses.size)
            assertFalse(lab.active)
            assertEquals(lab.starts, lab.stops)
        }
    }
}
