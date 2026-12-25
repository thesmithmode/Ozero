package ru.ozero.desktop.vpn.routing

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxRouteConfiguratorBrokerTest {
    @Test
    fun `idle cancellation and an incorrect mark leave the broker idle before a non-external lease`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            val configurator = LinuxRouteConfigurator()
            val plan = routePlan().copy(
                externalTunnel = false,
                bridgeRouteTables = emptyList(),
                dnsServers = emptyList(),
            )
            assertFalse(configurator.cancelPendingStart())
            assertThrows(IllegalArgumentException::class.java) {
                configurator.activate(plan.copy(interfaceName = "eth0")).close()
            }
            for (id in listOf("invalid", "12345678-1234-4234-8234-123456789ABC")) {
                assertThrows(IllegalArgumentException::class.java) {
                    configurator.createSingboxPolicyTunLease(
                        RoutePlan.SINGBOX_TUN_ADDRESSES,
                        RoutePlan.SINGBOX_TUN_MTU,
                        parentLeaseId = id,
                    ).close()
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                configurator.activate(plan.copy(fwmark = RoutePlan.MARKED_PROXY_FWMARK + 1))
            }
            assertTrue(requests(process).isEmpty())
            configurator.activate(plan).close()
            val frames = requests(process)
            assertEquals(listOf("start", "stop"), frames.map { it.getString("operation") })
            val payload = frames.first().getJSONObject("payload")
            assertFalse(payload.getBoolean("externalTunnel"))
            assertFalse(payload.has("policyFakeIpV6"))
        }
    }

    @Test
    fun `only Linux policy LAN bypass requests FakeIP protection including IPv4-only connections`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            val configurator = LinuxRouteConfigurator()
            for (ipv6 in listOf(false, true)) {
                val plan = routePlan().copy(
                    addresses = RoutePlan.SINGBOX_TUN_ADDRESSES.take(if (ipv6) 2 else 1),
                    tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(ipv6),
                    bypassLan = true,
                    dnsServers = listOf("1.1.1.1"),
                )
                configurator.activate(plan).close()
                configurator.activate(plan.copy(interfaceName = "ozero-fptn", bridgeRouteTables = emptyList())).close()
            }
            configurator.activate(routePlan()).close()
            val requests = requests(process)
            val starts = requests.filter { it.getString("operation") == "start" }.map { it.getJSONObject("payload") }
            assertEquals(listOf(true, false, true, false, false), starts.map { it.has("policyFakeIpV6") })
            for (start in starts.filter { it.has("policyFakeIpV6") }) {
                assertEquals(true, start.get("policyFakeIpV6"))
                assertEquals(listOf("1.1.1.1"), jsonValues(start, "dnsServers"))
                assertEquals("ozero-sbox", start.getString("interfaceName"))
            }
            requests.chunked(2).forEach { (start, stop) ->
                assertEquals("stop", stop.getString("operation"))
                assertEquals(start.getString("leaseId"), stop.getString("leaseId"))
            }
        }
    }

    @Test
    fun `route lease serializes the full helper plan and stops its exact lease`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val broker = InstalledBroker(process)

        try {
            val lease = LinuxRouteConfigurator().activate(routePlan())
            val start = requests(process).single()
            val payload = requireNotNull(start.optJSONObject("payload"))

            assertEquals("start", start.getString("operation"))
            assertEquals("routes", payload.getString("mode"))
            assertEquals(1, payload.getInt("version"))
            assertEquals("ozero-sbox", payload.getString("interfaceName"))
            assertEquals(RoutePlan.SINGBOX_TUN_ADDRESSES, jsonValues(payload, "addresses"))
            assertEquals(RoutePlan.SINGBOX_TUN_MTU, payload.getInt("mtu"))
            assertEquals(438, payload.getInt("fwmark"))
            assertEquals(routePlan().tunnelRoutes, jsonValues(payload, "tunnelRoutes"))
            assertEquals(routePlan().bypassRoutes, jsonValues(payload, "bypassRoutes"))
            assertEquals(listOf("100.64.0.1", "fd00::53"), jsonValues(payload, "dnsServers"))
            assertEquals(true, payload.getBoolean("externalTunnel"))
            assertEquals(listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE), jsonInts(payload, "bridgeRouteTables"))
            assertEquals(true, payload.getBoolean("consentHandover"))
            val handoverIdentity = requireNotNull(payload.optJSONObject("handoverIdentity"))
            assertEquals("tun0", handoverIdentity.getString("interfaceName"))
            assertEquals(7, handoverIdentity.getInt("interfaceIndex"))
            assertEquals("systemd-wg-quick", handoverIdentity.getString("manager"))

            lease.close()

            val operations = requests(process)
            assertEquals(listOf("start", "stop"), operations.map { it.getString("operation") })
            assertEquals(operations[0].getString("leaseId"), operations[1].getString("leaseId"))
        } finally {
            broker.close()
        }
    }

    @Test
    fun `grouped native and policy leases serialize explicit owner metadata without a legacy parent`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val broker = InstalledBroker(process)
        try {
            val configurator = LinuxRouteConfigurator()
            val group = "09c7ef09-5515-4d22-91cf-5fce81df09b4"
            val fptn = configurator.createFptnTunLease(group)
            val ur = configurator.createUrnetworkTunLease(listOf("10.88.0.2/32"), 1500, group)
            val parentIds = listOf(fptn.leaseId, ur.leaseId)
            val policy = configurator.createSingboxPolicyTunLease(
                listOf(RoutePlan.SINGBOX_TUN_ADDRESSES.first()),
                RoutePlan.SINGBOX_TUN_MTU,
                groupedParentLeaseIds = parentIds,
            )
            val payloads = requests(process).map { it.getJSONObject("payload") }
            assertEquals(listOf(group, group), payloads.take(2).map { it.getString("policyGroupId") })
            assertEquals(parentIds, jsonValues(payloads[2], "parentLeaseIds"))
            assertFalse(payloads[2].has("parentLeaseId"))
            policy.close()
            ur.close()
            fptn.close()
            val all = requests(process)
            assertEquals(
                all.take(3).map { it.getString("leaseId") }.reversed(),
                all.drop(3).map { it.getString("leaseId") }
            )
        } finally {
            broker.close()
        }
    }

    @Test
    fun `helper tunnel leases serialize mode specific metadata and release idempotently`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val broker = InstalledBroker(process)
        val configurator = LinuxRouteConfigurator()

        try {
            val singboxLease = configurator.createSingboxPolicyTunLease(
                addresses = RoutePlan.SINGBOX_TUN_ADDRESSES,
                mtu = RoutePlan.SINGBOX_TUN_MTU,
                parentLeaseId = "00000000-0000-0000-0000-000000000001",
            )
            val urnetworkLease = configurator.createUrnetworkTunLease(
                addresses = listOf("10.88.0.2/32", "fd88::2/128"),
                mtu = 1500,
            )
            val fptnLease = configurator.createFptnTunLease()
            val starts = requests(process)

            assertEquals(listOf("start", "start", "start"), starts.map { it.getString("operation") })
            assertEquals(
                listOf("singbox-tun", "urnetwork-tun", "fptn-tun"),
                starts.map { it.getJSONObject("payload").getString("mode") },
            )
            assertEquals("ozero-sbox", starts[0].getJSONObject("payload").getString("interfaceName"))
            assertEquals(
                "00000000-0000-0000-0000-000000000001",
                starts[0].getJSONObject("payload").getString("parentLeaseId"),
            )
            assertEquals(
                listOf("10.88.0.2/32", "fd88::2/128"),
                jsonValues(starts[1].getJSONObject("payload"), "addresses"),
            )
            assertEquals(1500, starts[1].getJSONObject("payload").getInt("mtu"))
            assertEquals("ozero-fptn", starts[2].getJSONObject("payload").getString("interfaceName"))
            assertEquals("LinuxHelperLease([redacted])", urnetworkLease.toString())

            fptnLease.close()
            urnetworkLease.close()
            urnetworkLease.close()
            singboxLease.close()

            val allRequests = requests(process)
            assertEquals(
                listOf("start", "start", "start", "stop", "stop", "stop"),
                allRequests.map { it.getString("operation") },
            )
            assertEquals(
                starts.map { it.getString("leaseId") },
                allRequests.drop(3).map { it.getString("leaseId") }.reversed(),
            )
        } finally {
            broker.close()
        }
    }

    @Test
    fun `route start failure retains cleanup lease when both rollback attempts fail`() {
        assumeLinux()
        val process = FakeBrokerProcess(startError = "synthetic route activation failure", stopFailureCount = 2)
        val broker = InstalledBroker(process)

        try {
            val failure = assertThrows(RouteConfigurationException::class.java) {
                LinuxRouteConfigurator().activate(routePlan())
            }
            val pendingCleanup = failure.pendingCleanup

            assertNotNull(pendingCleanup)
            assertTrue(failure.cause is RouteConfigurationException)
            assertTrue(failure.cause?.suppressed?.isNotEmpty() == true)
            assertEquals(listOf("start", "stop", "stop"), requests(process).map { it.getString("operation") })
            assertEquals(1, requests(process).map { it.getString("leaseId") }.distinct().size)

            pendingCleanup?.close()

            assertEquals(listOf("start", "stop", "stop", "stop"), requests(process).map { it.getString("operation") })
        } finally {
            broker.close()
        }
    }

    @Test
    fun `broker framing preserves control characters inside one address field`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            val configurator = LinuxRouteConfigurator()
            val addresses = listOf("10.88.0.2/32", "x\\\"\b\u000c\n\r\t\u0001")
            configurator.createUrnetworkTunLease(addresses, 1500).close()
            configurator.createSingboxPolicyTunLease(RoutePlan.SINGBOX_TUN_ADDRESSES, RoutePlan.SINGBOX_TUN_MTU).close()
            val frames = requests(process)
            assertEquals(listOf("start", "stop", "start", "stop"), frames.map { it.getString("operation") })
            assertEquals(addresses, jsonValues(frames[0].getJSONObject("payload"), "addresses"))
            assertEquals(false, frames[2].getJSONObject("payload").has("parentLeaseId"))
        }
    }

    @Test
    fun `handover requires both consent and a confirmed owner before contacting the broker`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            val configurator = LinuxRouteConfigurator()
            for (plan in listOf(
                routePlan().copy(handoverIdentity = null),
                routePlan().copy(consentHandover = false),
            )) {
                assertThrows(IllegalArgumentException::class.java) { configurator.activate(plan) }
            }
            assertTrue(requests(process).isEmpty())
        }
    }

    @Test
    fun `startup guard owns exact route handoffs and is closed only after candidate cleanup`() {
        assumeLinux()
        val process = FakeBrokerProcess(startResultOverride = JSONObject().put("ready", "READY"))
        InstalledBroker(process).use {
            val configurator = LinuxRouteConfigurator()
            val guard = configurator.createStartupGuardLease()
            val safePlan = routePlan().copy(
                bridgeRouteTables = emptyList(), consentHandover = false, handoverIdentity = null,
            )
            assertEquals("LinuxStartupGuardLease([redacted])", guard.toString())
            assertThrows(IllegalArgumentException::class.java) { configurator.activateGuarded(routePlan(), guard) }
            assertThrows(IllegalArgumentException::class.java) {
                configurator.activateGuarded(safePlan.copy(interfaceName = "ozero-fptn"), guard)
            }
            repeat(2) { configurator.activateGuarded(safePlan, guard).close() }
            guard.close()
            guard.close()
            assertThrows(IllegalStateException::class.java) { configurator.activateGuarded(safePlan, guard) }
            val frames = requests(process)
            assertEquals(
                listOf("start", "start", "stop", "start", "stop", "stop"),
                frames.map {
                    it.getString("operation")
                }
            )
            val guardId = frames.first().getString("leaseId")
            val initial = frames.first().getJSONObject("payload")
            assertEquals(setOf("version", "mode"), initial.keys().asSequence().toSet())
            assertEquals("startup-guard", initial.getString("mode"))
            for (index in listOf(1, 3)) {
                val start = frames[index]
                val payload = start.getJSONObject("payload")
                assertEquals(guardId, payload.getString("startupGuardId"))
                assertFalse(payload.getBoolean("consentHandover"))
                assertEquals(start.getString("leaseId"), frames[index + 1].getString("leaseId"))
            }
            assertEquals(guardId, frames.last().getString("leaseId"))
        }
    }

    @Test
    fun `malformed startup READY rolls back exact guard and failed Stop retains its owner`() {
        assumeLinux()
        for (invalid in listOf(
            JSONObject(), JSONObject().put("mode", "startup-guard"),
            JSONObject().put("ready", "READY").put("pid", 42)
        )) {
            val process = FakeBrokerProcess(startResultOverride = invalid)
            InstalledBroker(process).use {
                assertThrows(RouteConfigurationException::class.java) {
                    LinuxRouteConfigurator().createStartupGuardLease()
                }
                val frames = requests(process)
                assertEquals("start", frames.first().getString("operation"))
                assertEquals("stop", frames.last().getString("operation"))
                assertEquals(1, frames.map { it.getString("leaseId") }.distinct().size)
            }
        }
        val process = FakeBrokerProcess(startResultOverride = JSONObject().put("ready", "READY"), stopFailureCount = 1)
        InstalledBroker(process).use {
            val configurator = LinuxRouteConfigurator()
            val guard = configurator.createStartupGuardLease()
            assertThrows(RouteConfigurationException::class.java) { guard.close() }
            assertThrows(IllegalStateException::class.java) { guard.activeId() }
            guard.close()
            assertEquals(listOf("start", "stop", "stop"), requests(process).map { it.getString("operation") })
            assertEquals(1, requests(process).map { it.getString("leaseId") }.distinct().size)
        }
    }

    @Test
    fun `startup numeric bootstrap explicitly refuses unscoped DNS and disabled IPv6`() {
        val numeric = SingboxPolicyTunRunner.resolveStartupGuardedUpstreams(listOf("192.0.2.2", "2001:db8::2"), true)
        assertEquals(listOf("192.0.2.2/32", "2001:db8::2/128"), numeric)
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunRunner.resolveStartupGuardedUpstreams(listOf("192.0.2.2", "example.test"), true)
        }
        assertThrows(RouteConfigurationException::class.java) {
            SingboxPolicyTunRunner.resolveStartupGuardedUpstreams(listOf("2001:db8::2"), false)
        }
    }

    private fun routePlan() = RoutePlan(
        interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE,
        addresses = RoutePlan.SINGBOX_TUN_ADDRESSES,
        mtu = RoutePlan.SINGBOX_TUN_MTU,
        fwmark = RoutePlan.MARKED_PROXY_FWMARK,
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
        bypassRoutes = listOf("198.51.100.10/32"),
        externalTunnel = true,
        dnsServers = listOf("100.64.0.1", "fd00::53"),
        bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE),
        consentHandover = true,
        handoverIdentity = LinuxRouteHandoverIdentity("tun0", 7, "systemd-wg-quick"),
    )

    private fun requests(process: FakeBrokerProcess): List<JSONObject> =
        process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence()
            .filter(String::isNotBlank)
            .map(::JSONObject)
            .toList()

    private fun jsonValues(payload: JSONObject, field: String): List<String> =
        payload.getJSONArray(field).let { values -> (0 until values.length()).map(values::getString) }

    private fun jsonInts(payload: JSONObject, field: String): List<Int> =
        payload.getJSONArray(field).let { values -> (0 until values.length()).map(values::getInt) }

    private fun assumeLinux() = assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

    private class InstalledBroker(process: FakeBrokerProcess) : AutoCloseable {
        private val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        private val registration = try {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client)
        } catch (failure: Throwable) {
            runCatching { client.close() }.onFailure(failure::addSuppressed)
            throw failure
        }

        override fun close() {
            try {
                client.close()
            } finally {
                registration.close()
            }
        }
    }
}
