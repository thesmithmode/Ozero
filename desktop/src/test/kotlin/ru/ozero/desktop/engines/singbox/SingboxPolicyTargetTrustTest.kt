package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTargetTrustTest {
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
    private val active = Session("masque", "127.0.0.1", 28001)
    private val secondary = Session("opera", "::1", 28002)
    private val sessions = listOf(active, secondary)

    @Test
    fun `choosing a secondary default binds the final route to that exact live session`() {
        val selected = policy.copy(defaultEngineId = secondary.engineId)
        val source = SingboxPolicyTunConfig.build(selected, active, sessions)
        val root = JSONObject(source)
        val entries = root.getJSONArray("outbounds")
        val matching = (0 until entries.length()).map(entries::getJSONObject).single {
            it.optInt("server_port") == secondary.port
        }
        assertEquals(matching.getString("tag"), root.getJSONObject("route").getString("final"))
        assertEquals(secondary.host, matching.getString("server"))
        val parsed = SingboxPolicyTunConfig.parse(source, active, sessions)
        assertTrue(parsed.upstreamHosts.containsAll(secondary.upstreamHosts))
    }

    @Test
    fun `unregistered selector and detour outbounds cannot bypass the selected engine`() {
        val source = SingboxPolicyTunConfig.build(policy, active)
        val extras = listOf(
            JSONObject().put("type", "selector").put("tag", "fallback")
                .put("outbounds", JSONArray().put("engine").put("block")),
            JSONObject().put("type", "socks").put("tag", "extra").put("detour", "engine"),
        )
        for (extra in extras) {
            val root = JSONObject(source)
            root.getJSONArray("outbounds").put(extra)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(root.toString(), active)
            }
            assertEquals("Policy outbounds must belong to a selected engine or a reserved action.", failure.message)
        }
    }

    @Test
    fun `a secondary engine must keep its registered endpoint even when not selected by default`() {
        val source = SingboxPolicyTunConfig.build(policy, active, sessions)
        val valid = SingboxPolicyTunConfig.parse(source, active, sessions)
        assertTrue(valid.ipv6Enabled)
        for (replacement in listOf(
            secondary.copy(host = "127.0.0.1"),
            secondary.copy(port = secondary.port + 1),
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(source, active, listOf(active, replacement))
            }
            assertEquals("The engine outbound does not match the selected desktop proxy session.", failure.message)
        }
        val single = SingboxPolicyTunConfig.build(policy, active)
        val missing = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(single, active, sessions)
        }
        assertEquals("Every live policy engine must have a bound sing-box outbound.", missing.message)
    }

    @Test
    fun `non loopback address remains invalid even if the session advertises it`() {
        val remote = active.copy(host = "192.0.2.1")
        val source = SingboxPolicyTunConfig.build(policy, remote)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(source, remote)
        }
        assertEquals("The engine outbound must use a loopback SOCKS endpoint.", failure.message)
    }

    @Test
    fun `active and inactive session identifiers have independent uniqueness requirements`() {
        val duplicate = secondary.copy(port = 28003)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.build(policy, active, sessions + duplicate)
        }
        assertEquals("Live policy engine identifiers must be unique.", failure.message)
        assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.build(policy, active, emptyList()) }
    }

    @Test
    fun `only the configured address family can appear on the tunnel`() {
        for (ipv6 in listOf(true, false)) {
            val source = SingboxPolicyTunConfig.build(policy, active, ipv6Enabled = ipv6)
            val config = SingboxPolicyTunConfig.parse(source, active, ipv6Enabled = ipv6)
            assertEquals(ipv6, config.ipv6Enabled)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(source, active, ipv6Enabled = !ipv6)
            }
            assertEquals("sing-box TUN addresses do not match the requested IPv6 capability.", failure.message)
        }
    }

    @Test
    fun `protected resolver must appear exactly once and use a canonical IPv4 address`() {
        val source = SingboxPolicyTunConfig.build(policy, active, dnsServerAddress = "192.0.2.0")
        assertEquals("192.0.2.0", SingboxPolicyTunConfig.parse(source, active).dnsServerAddress)
        for (duplicate in listOf(true, false)) {
            val json = JSONObject(source)
            val servers = json.getJSONObject("dns").getJSONArray("servers")
            val index = (0 until servers.length()).single {
                servers.getJSONObject(it).getString("tag") == SingboxPolicyTunConfig.ENGINE_DNS_TAG
            }
            if (duplicate) servers.put(servers.getJSONObject(index)) else servers.remove(index)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(json.toString(), active)
            }
            assertEquals("The policy configuration requires a protected real-DNS resolver.", failure.message)
        }
        for (invalid in listOf("1..2.3", "192.0.2.256", "abc.1.1.1", "192.0.2.99999999999", "1.1.1.01")) {
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(policy, active, dnsServerAddress = invalid)
            }
        }
    }

    @Test
    fun `malformed reserved outbounds cannot be accepted as ordinary extra entries`() {
        val source = SingboxPolicyTunConfig.build(policy, active)
        val edits = listOf<(JSONArray) -> Unit>(
            { it.put(0, "engine") },
            { it.getJSONObject(0).put("type", "direct") },
            { it.getJSONObject(0).remove("server") },
            { it.getJSONObject(0).put("tag", " engine") },
            { it.getJSONObject(0).put("tag", " ") },
            { it.getJSONObject(0).put("type", "") },
            { entries ->
                val block = (0 until entries.length()).map(entries::getJSONObject).single {
                    it.getString("tag") == "block"
                }
                block.put("type", "direct")
            },
            { entries -> repeat(65) { entries.put(JSONObject()) } },
        )
        for (edit in edits) {
            val json = JSONObject(source)
            edit(json.getJSONArray("outbounds"))
            assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(json.toString(), active) }
        }
    }

    @Test
    fun `DNS interception and an explicit final destination are required`() {
        val json = JSONObject(SingboxPolicyTunConfig.build(policy, active))
        val route = json.getJSONObject("route")
        val rules = route.remove("rules")
        val missingRules = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(json.toString(), active)
        }
        assertEquals("Policy DNS interception rules are required.", missingRules.message)
        route.put("rules", rules)
        route.remove("final")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(json.toString(), active)
        }
        assertEquals("sing-box policy TUN must have an explicit final outbound.", failure.message)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `multiple bridge interfaces remain ambiguous with and without parent leases`() {
        for (leased in listOf(false, true)) {
            val bridges = (1..2).map {
                DesktopPolicyTunBridgeTarget(
                    engineId = "bridge-$it",
                    interfaceName = "ozero$it",
                    upstreamHosts = listOf("bridge$it.example"),
                    parentHelperLeaseId = if (leased) "parent-$it" else null,
                )
            }
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(policy, active, listOf(active) + bridges)
            }
            assertTrue(failure.message.orEmpty().contains("one helper-owned"))
        }
    }

    private data class Session(
        override val engineId: String,
        override val host: String,
        override val port: Int,
    ) : DesktopPolicyTunOutboundTarget {
        override val upstreamHosts = listOf("$engineId.example")
        override val isBridge = false
        override val interfaceName: String? = null
        override val parentHelperLeaseId: String? = null
        override val supportsIpv6 = true

        override fun outboundJson(): JSONObject = JSONObject()
            .put("type", "socks")
            .put("server", host)
            .put("server_port", port)
    }
}
