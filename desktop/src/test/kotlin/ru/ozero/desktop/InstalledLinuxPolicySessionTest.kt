package ru.ozero.desktop

import java.io.UncheckedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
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
    fun `direct nft groups and standalone proof require an isolated static resolver`() {
        val groups = "OZERO_INSTALLED_POLICY_GROUPS"
        val direct = "OZERO_INSTALLED_POLICY_DIRECT_NFT"
        val proof = "OZERO_INSTALLED_STATIC_DNS_PROOF_LAB"
        fun isStatic(vararg flags: String) = InstalledLinuxPolicyTunSmoke.usesStaticLabResolver {
            if (it in flags) "1" else "0"
        }
        assertTrue(!isStatic())
        assertTrue(!isStatic(groups))
        assertTrue(isStatic(proof))
        assertTrue(isStatic(groups, direct))
        assertThrows(IllegalStateException::class.java) { isStatic(direct) }
        assertThrows(IllegalStateException::class.java) { isStatic(groups, proof) }
        val resolver = listOf("nameserver 192.0.2.2", "options timeout:4 attempts:1")
        InstalledLinuxPolicyTunSmoke.requireLabResolver(resolver, staticDns = true)
        assertThrows(IllegalStateException::class.java) { InstalledLinuxPolicyTunSmoke.requireLabResolver(resolver) }
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireLabResolver(resolver + "nameserver 127.0.0.53", staticDns = true)
        }
    }

    @Test
    fun `UDP no route is blocked even when wrapped by DatagramSocket connect`() {
        assertTrue(!InstalledLinuxIpv6BlockSmoke.udpProbe { throw NoRouteToHostException() })
        assertTrue(!InstalledLinuxIpv6BlockSmoke.udpProbe { throw UncheckedIOException(NoRouteToHostException()) })
        assertTrue(InstalledLinuxIpv6BlockSmoke.udpProbe { true })
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxIpv6BlockSmoke.udpProbe { error("invalid witness") }
        }
    }

    @Test
    fun `network difference reports changed categories without route values`() {
        val before = listOf("[]", "[]", "[{\"dst\":\"secret\",\"metric\":1}]", "[]", "[]")
        val after = listOf("[]", "[]", "[{\"dst\":\"other\",\"metric\":2}]", "[]", "[]")
        assertEquals(
            "ipv6-routes (entries=1->1, fields=dst,metric)",
            networkSnapshotDifference(before, after),
        )
    }

    @Test
    fun `group preflight accepts the exact default route with a newline and rejects other routes`() {
        val lab = Lab().apply { defaultRoute = "default via 192.0.2.2 dev lab0\n" }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, physicalDefault = true)
        assertEquals(listOf(peer, ipv4, dns, ipv6), lab.routes)

        val invalidRoutes =
            listOf(
                "",
                "default via 192.0.2.3 dev lab0\n",
                "default via 192.0.2.2 dev lab0\ndefault via 192.0.2.3 dev lab0\n",
            )
        for (route in invalidRoutes) {
            lab.defaultRoute = route
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, physicalDefault = true)
            }
        }
        lab.defaultRoute = "default via 192.0.2.2 dev lab0\n"
        lab.existingRoute = ipv6
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, physicalDefault = true)
        }
    }

    @Test
    fun `preflight requires the lab subnet and rejects pre-existing routes to every test destination`() {
        val lab = Lab()
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab)
        assertEquals(listOf(peer, ipv4, dns, ipv6), lab.routes)
        for (destination in listOf(ipv4, ipv6, dns)) {
            val routed = Lab().apply { existingRoute = destination }
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireLabNetwork(routed)
            }
            val expected = if (destination == ipv6) {
                "Unexpected pre-existing IPv6 route"
            } else {
                "Unexpected pre-existing route to $destination"
            }
            assertEquals(expected, failure.message)
        }
        lab.address = "inet 192.0.2.1/32 "
        assertThrows(IllegalStateException::class.java) { InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab) }
    }

    @Test
    fun `FPTN isolated peer avoids reserved Bridge addresses without admitting another gateway`() {
        val lab = Lab().apply {
            address = "inet 192.0.2.129/30 "
            defaultRoute = "default via 192.0.2.130 dev lab0"
        }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, physicalDefault = true, fptn = true)
        assertEquals(listOf("192.0.2.130", ipv4, dns, ipv6), lab.routes)
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, physicalDefault = true)
        }
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, fptn = true)
        }
        lab.defaultRoute = "default via 192.0.2.2 dev lab0"
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, physicalDefault = true, fptn = true)
        }
        lab.defaultRoute = "default via 192.0.2.130 dev lab0"
        for (address in listOf("inet 192.0.2.1/30 ", "inet 192.0.2.129/30 \ninet 192.0.2.1/30 ")) {
            lab.address = address
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireLabNetwork(lab, physicalDefault = true, fptn = true)
            }
        }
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

    @Test
    fun `policy entry refuses an untrusted marker or wrong resolver before inspection and authorization`() {
        val invalid = listOf(
            LabMetadata(markerOwner = "user"),
            LabMetadata(markerWritable = true),
            LabMetadata(markedNamespace = "net:[99]"),
            LabMetadata(resolverLines = listOf("nameserver 192.0.2.1", "nameserver 127.0.0.53")),
        )
        for (files in invalid) {
            val lab = Lab(files)
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.run(lab, "1") { _, _ -> throw AssertionError("Unexpected launch") }
            }
            assertTrue(lab.commands.isEmpty())
            assertEquals(0, lab.authorizationChecks)
        }
    }

    @Test
    fun `only explicit policy mode can reach the policy broker`() {
        for (value in listOf(null, "0", "true", "1 ")) {
            val lab = Lab()
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.run(lab, value) { _, _ -> throw AssertionError("Unexpected launch") }
            }
            assertTrue(failure.message.orEmpty().contains("refuses external interfaces"))
            assertEquals(0, lab.authorizationChecks)
        }
    }

    @Test
    fun `policy run waits for helper exit before comparing all network state`() {
        for (authorized in listOf(true, false)) {
            val lab = Lab().apply { authorization = authorized }
            val helper = Broker(exited = true)
            InstalledLinuxVpnLifecycleSmoke.run(lab, "1") { dependencies, available ->
                assertEquals(lab, dependencies)
                assertEquals(authorized, available)
                assertEquals(1, lab.authorizationChecks)
                assertEquals(5, lab.snapshots.size)
                assertEquals(listOf(peer, ipv4, dns, ipv6), lab.routes)
                helper
            }
            assertEquals(listOf(10L), helper.waits)
            assertEquals(10, lab.snapshots.size)
            assertEquals(lab.snapshots.take(5), lab.snapshots.takeLast(5))
        }
        for (helper in listOf(null, Broker(exited = false))) {
            val lab = Lab()
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.run(lab, "1") { _, _ -> helper }
            }
            assertEquals("Policy helper broker did not exit", failure.message)
            assertEquals(10, lab.snapshots.size)
            assertEquals(lab.snapshots.take(5), lab.snapshots.takeLast(5))
            if (helper != null) assertEquals(listOf(10L), helper.waits)
        }
        val lab = Lab()
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.run(lab, "1") { _, _ ->
                lab.changedRules = true
                Broker(exited = true)
            }
        }
        assertEquals(
            "Policy smoke did not restore the isolated network: ipv6-rules (entries=1->1, fields=snapshot)",
            failure.message,
        )
        val primary = IllegalArgumentException("policy exercise failed")
        lab.changedRules = false
        val exerciseFailure = assertThrows(IllegalArgumentException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.run(lab, "1") { _, _ ->
                lab.changedRules = true
                throw primary
            }
        }
        assertTrue(exerciseFailure === primary)
        assertEquals(
            "Policy smoke did not restore the isolated network: ipv6-rules (entries=1->1, fields=snapshot)",
            exerciseFailure.suppressed.single().message,
        )
    }

    private data class LabMetadata(
        override val markerOwner: String = "root",
        override val markerWritable: Boolean = false,
        override val markedNamespace: String = "net:[42]\n",
        override val currentNamespace: String = "net:[42]",
        override val resolverLines: List<String> = listOf("nameserver 127.0.0.53"),
    ) : InstalledLinuxPolicyTunSmoke.LabFiles

    private class Broker(private val exited: Boolean) : Process() {
        val waits = mutableListOf<Long>()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waits += unit.toSeconds(timeout)
            return exited
        }
        override fun waitFor(): Int = error("Unexpected unbounded wait")
        override fun exitValue(): Int = error("Unexpected exit code check")
        override fun destroy(): Unit = error("Unexpected destroy")
        override fun getInputStream(): Nothing = error("Unexpected read")
        override fun getErrorStream(): Nothing = error("Unexpected read")
        override fun getOutputStream(): Nothing = error("Unexpected write")
    }

    private inner class Lab(override val labFiles: LabMetadata = LabMetadata()) : RunDependencies {
        val commands = mutableListOf<List<String>>()
        val snapshots = mutableListOf<List<String>>()
        var authorization = true
        var authorizationChecks = 0
        var changedRules = false
        override val osName = "Linux"
        override val helperAvailable = true
        var address = "inet 192.0.2.1/30 "
        var existingRoute: String? = null
        var defaultRoute = ""
        var ipv6Available = false
        val routes = mutableListOf<String>()
        val requests = mutableListOf<String>()

        override fun ip(vararg arguments: String): CommandResult {
            val args = arguments.toList()
            commands += args
            if ("-j" in args) {
                snapshots += args
                val changed = changedRules && "-6" in args && "rule" in args
                val value = if (changed) "changed" else args.joinToString()
                return CommandResult(0, "[{\"snapshot\":\"$value\"}]")
            }
            if (args == listOf("-o", "link", "show")) return CommandResult(0, "1: lo: UP\n2: lab0@if5: UP")
            if (args == listOf("-4", "-o", "addr", "show", "dev", "lab0")) return CommandResult(0, address)
            // The isolated lab has no default route in either family.
            if (args == listOf("-4", "route", "show", "default") ||
                args == listOf("-6", "route", "show", "default")
            ) {
                return CommandResult(0, defaultRoute)
            }
            val destination = args.last()
            routes += destination
            if (args == listOf("route", "get", destination)) {
                return CommandResult(if (destination == existingRoute) 0 else 2, "")
            }
            assertEquals(listOf(if (':' in destination) "-6" else "-4", "route", "get", destination), args)
            if (destination == ipv6 && !ipv6Available) {
                return CommandResult(if (destination == existingRoute) 0 else 2, "")
            }
            val device = if (destination == peer || defaultRoute.isNotBlank()) {
                "lab0"
            } else {
                RoutePlan.SINGBOX_LINUX_INTERFACE
            }
            return CommandResult(0, "$destination dev $device")
        }

        fun verify(
            answer: String = fakeIp,
            badMarker: String? = null,
            connect: () -> Unit = { throw ConnectException() },
            stillAvailable: Boolean = false,
        ) {
            ipv6Available = true
            InstalledLinuxPolicyTunSmoke.verifySession(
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
        }

        override fun pkexecAuthorizationAvailable(): Boolean {
            authorizationChecks++
            return authorization
        }
        override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): Nothing =
            error("Unexpected session")
    }
}
