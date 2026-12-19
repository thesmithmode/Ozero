package ru.ozero.desktop

import java.net.ConnectException
import java.net.SocketTimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.CommandResult
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.vpn.routing.RoutePlan

class InstalledLinuxPolicySessionTest {
    private val peer = "192.0.2.2"
    private val ipv4 = "203.0.113.7"
    private val ipv6 = "2001:db8::7"
    private val dns = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS
    private val fakeIp = "198.18.0.2"

    @Test
    fun `preflight requires the lab subnet and rejects pre-existing routes to every test destination`() {
        val lab = Lab()
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab)
        assertEquals(listOf(peer, ipv4, ipv6, dns), lab.routes)
        for (destination in listOf(ipv4, ipv6, dns)) {
            val routed = Lab().apply { existingRoute = destination }
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireLabNetwork(routed)
            }
            assertEquals("Unexpected pre-existing route to $destination", failure.message)
        }
        lab.address = "inet 192.0.2.1/32 "
        assertThrows(IllegalStateException::class.java) { InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab) }
    }

    @Test
    fun `peer refusal still requires a routed but unavailable data path`() {
        val lab = Lab()
        lab.verify()
        assertEquals(listOf(ipv4, ipv6, fakeIp, ipv4), lab.requests)
        assertEquals(listOf(peer, ipv4, ipv6, dns, fakeIp, peer, ipv4, ipv4), lab.routes)

        val accepting = assertThrows(IllegalStateException::class.java) { Lab().verify(connect = {}) }
        assertTrue(accepting.message.orEmpty().contains("still accepting"))
        assertThrows(SocketTimeoutException::class.java) { Lab().verify(connect = { throw SocketTimeoutException() }) }
        val fallback = assertThrows(IllegalStateException::class.java) { Lab().verify(stillAvailable = true) }
        assertTrue(fallback.message.orEmpty().contains("traffic succeeded"))
    }

    @Test
    fun `system DNS mismatch stops traffic and an incorrect marker stops further requests`() {
        val lab = Lab()
        val failure = assertThrows(IllegalStateException::class.java) { lab.verify(answer = ipv4) }
        assertTrue(failure.message.orEmpty().contains("System resolution"))
        assertTrue(lab.requests.isEmpty())
        val destinations = listOf(ipv4, ipv6, fakeIp)
        destinations.forEachIndexed { index, destination ->
            val wrong = Lab()
            assertThrows(IllegalStateException::class.java) { wrong.verify(badMarker = destination) }
            assertEquals(destinations.take(index + 1), wrong.requests)
        }
    }

    private inner class Lab : RunDependencies {
        override val osName = "Linux"
        override val helperAvailable = true
        var address = "inet 192.0.2.1/30 "
        var existingRoute: String? = null
        val routes = mutableListOf<String>()
        val requests = mutableListOf<String>()

        override fun ip(vararg arguments: String): CommandResult {
            val args = arguments.toList()
            if (args == listOf("-o", "link", "show")) return CommandResult(0, "1: lo: UP\n2: lab0@if5: UP")
            if (args == listOf("-4", "-o", "addr", "show", "dev", "lab0")) return CommandResult(0, address)
            val destination = args.last()
            routes += destination
            if (args == listOf("route", "get", destination)) {
                return CommandResult(if (destination == existingRoute) 0 else 2, "")
            }
            assertEquals(listOf(if (':' in destination) "-6" else "-4", "route", "get", destination), args)
            val device = if (destination == peer) "lab0" else RoutePlan.SINGBOX_LINUX_INTERFACE
            return CommandResult(0, "$destination dev $device")
        }

        fun verify(
            answer: String = fakeIp,
            badMarker: String? = null,
            connect: () -> Unit = { throw ConnectException() },
            stillAvailable: Boolean = false,
        ) = InstalledLinuxPolicyTunSmoke.verifySession(
            this,
            query = { fakeIp },
            resolve = {
                assertEquals("ozero.test", it)
                listOf(answer)
            },
            request = { destination, port ->
                assertEquals(18_080, port)
                requests += destination
                when {
                    requests.size == 4 && !stillAvailable -> throw ConnectException()
                    destination == badMarker -> "unexpected"
                    destination == ipv4 -> "policy-ipv4"
                    destination == ipv6 -> "policy-ipv6"
                    destination == fakeIp -> "policy-domain"
                    else -> error("Unexpected target")
                }
            },
            connect = { destination, port ->
                assertEquals(peer, destination)
                assertEquals(1081, port)
                connect()
            },
        )

        override fun pkexecAuthorizationAvailable(): Boolean = error("Unexpected authorization")
        override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): Nothing =
            error("Unexpected session")
    }
}
