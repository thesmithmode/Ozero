package ru.ozero.shared.routing

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

class RoutingModelBoundaryRegressionTest {
    @Test
    fun `remote rule set edits retain selection and reject duplicate and unsafe endpoints`() {
        val group = RoutingGroup("group", "Group", false, RoutingGroupAction.Auto)
        val draft = RoutingGroupDraft(group)
            .saveRemoteRuleSet(null, "one", "https://example.org/one.srs", RuleSetKind.DOMAIN)
            .saveRemoteRuleSet(null, "two", "https://example.org/two.srs", RuleSetKind.IP)
        val deselected = draft.toggleRemoteRuleSet("one")
        assertFalse("one" in deselected.remoteRuleSetIds)
        assertTrue("one" in deselected.toggleRemoteRuleSet("one").remoteRuleSetIds)
        assertEquals(deselected, deselected.toggleRemoteRuleSet("missing"))
        val renamed = deselected.saveRemoteRuleSet("one", "renamed", "https://example.org/new.srs", RuleSetKind.DOMAIN)
        assertFalse("renamed" in renamed.remoteRuleSetIds)
        assertThrows(RoutingDraftFailure::class.java) {
            draft.saveRemoteRuleSet("one", "two", "https://example.org/a.srs", RuleSetKind.DOMAIN)
        }
        for (url in listOf("https://user@example.org/a", "https://example.org/a#part", "https://example.org:0/a")) {
            assertThrows(RoutingDraftFailure::class.java) {
                draft.saveRemoteRuleSet(null, "three", url, RuleSetKind.DOMAIN)
            }
        }
        assertEquals(
            "https://example.org:443/a",
            draft.saveRemoteRuleSet(null, "three", "https://example.org:443/a", RuleSetKind.DOMAIN)
                .remoteRuleSets.last().url,
        )
    }

    @Test
    fun `address parsing covers family limits and invalid numeric forms`() {
        assertEquals("0.0.0.0/0", RoutingAddresses.network("192.0.2.1/0").prefix)
        assertEquals("2001:db8::/32", RoutingAddresses.network("2001:db8::1/32").prefix)
        assertEquals("2001:db8:1:2:3:4:5:6", RoutingAddresses.ip("2001:db8:1:2:3:4:5:6").literal)
        for (value in listOf("", " 1.2.3.4", "1.2.3.4\u0000", "fe80::1%eth0", "1.2.3", "1.02.3.4", "1.2.3.256")) {
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.ip(value) }
        }
        for (value in listOf("192.0.2.1", "192.0.2.1/33", "2001:db8::1/129", "192.0.2.1/-1")) {
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.network(value) }
        }
    }

    @Test
    fun `query guards reject altered types fields and server`() {
        val guards = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "protected")
        SingboxPolicyDnsRules.requireQueryTypeGuards(guards, "protected")
        for (index in 0..1) {
            val malformed = JSONArray(guards.toString())
            malformed.getJSONObject(index).put("extra", true)
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyDnsRules.requireQueryTypeGuards(malformed, "protected")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(guards, "other")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(guards, "protected", offset = 1)
        }
        val wrongTypes = JSONArray(guards.toString())
        wrongTypes.getJSONObject(0).getJSONArray("query_type").put(0, 64)
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(wrongTypes, "protected")
        }
        val wrongAddressTypes = JSONArray(guards.toString())
        wrongAddressTypes.getJSONObject(1).getJSONArray("query_type").put(1, "A")
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(wrongAddressTypes, "protected")
        }
    }

    @Test
    fun `DNS provider matching rejects malformed TLS port and dual dial paths`() {
        val provider = DnsProvider.CLOUDFLARE
        val original = requireNotNull(provider.toSingboxServer("dns", detour = "engine"))
        assertTrue(provider.matchesSingboxServer(original))
        for (mutate in listOf<(org.json.JSONObject) -> Unit>(
            { it.remove("tls") },
            { it.put("server_port", "443") },
            { it.put("bind_interface", "tun0") },
            { it.getJSONObject("tls").put("enabled", false) },
            { it.getJSONObject("tls").put("server_name", "other.example") },
        )) {
            val malformed = org.json.JSONObject(original.toString()).also(mutate)
            assertFalse(provider.matchesSingboxServer(malformed))
        }
    }

    @Test
    fun `tunnel DNS requires a valid protected server tag`() {
        val group = RoutingGroup(
            "group", "Group", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
            dnsMode = RoutingDnsMode.TUNNEL,
        )
        fun compile(tag: String?) = RoutingConfigSingboxCompiler.compile(
            config = RoutingConfig(groups = listOf(group)),
            activeEngine = RoutingEngineOutbound("engine"),
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            resolveServerTag = tag,
        )
        for (invalid in listOf(null, "", "bad tag")) {
            assertThrows(IllegalArgumentException::class.java) { compile(invalid) }
        }
        assertEquals("protected", compile("protected").dnsRules.getJSONObject(0).getString("server"))
        for (invalid in listOf("", "-bad", "bad tag")) {
            assertThrows(IllegalArgumentException::class.java) { RoutingEngineOutbound(invalid) }
        }
    }

    @Test
    fun `conflicting definitions for the same remote tag fail closed`() {
        val first = RemoteRuleSet("same", "https://example.org/a", RuleSetKind.DOMAIN)
        val groups = listOf(first, first).mapIndexed { index, remote ->
            RoutingGroup(
                "g$index", "Group", true, RoutingGroupAction.Auto,
                RoutingGroupSources(remoteRuleSets = listOf(remote)),
            )
        }
        var calls = 0
        val files = object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry): String? = null
            override fun remotePath(remote: RemoteRuleSet): String = "/rules/${calls++}.srs"
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoutingConfigSingboxCompiler.compile(
                config = RoutingConfig(groups = groups),
                activeEngine = RoutingEngineOutbound("engine"),
                files = files,
                fakeipServerTag = "fake",
                directDnsServerTag = "direct-dns",
            )
        }
    }
}
