package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

class RoutingConfigEdgeCoverageTest {
    private val files = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry): String? = null
        override fun remotePath(remote: RemoteRuleSet) = "/rules/${remote.id}.srs"
    }

    private fun compile(config: RoutingConfig) = RoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = RoutingEngineOutbound("active"),
        engineOutbounds = mapOf("bridge" to RoutingEngineOutbound("bridge", isBridge = true)),
        files = files,
        fakeipServerTag = "fake",
        directDnsServerTag = "direct-dns",
        resolveServerTag = "resolve",
    )

    @Test
    fun `oversized domain and CIDR inputs are rejected by canonicalizers`() {
        assertNull(RoutingConfigCodec.canonicalDomain("a".repeat(2049)))
        assertNull(RoutingConfigCodec.canonicalDomain(List(5) { "a".repeat(60) }.joinToString(".")))
        assertNull(RoutingConfigCodec.canonicalCidr("1".repeat(129) + "/24"))
        assertEquals("example.org", RoutingConfigCodec.canonicalDomain(" Example.org "))
        assertEquals("192.0.2.0/24", RoutingConfigCodec.canonicalCidr(" 192.0.2.0/24 "))
    }

    @Test
    fun `bridge selected as final engine requires protected resolution`() {
        val result = compile(
            RoutingConfig(finalAction = RoutingGroupAction.engine("bridge"), privateDirect = false),
        )
        assertTrue(result.finalIsBridge)
        assertEquals("bridge", result.finalTag)
        assertEquals("resolve", result.routeRules.getJSONObject(0).getString("action"))
    }

    @Test
    fun `remote rule sets with the same identifier must have the same definition`() {
        fun group(id: String, kind: RuleSetKind) = RoutingGroup(
            id, id, true, RoutingGroupAction.Auto,
            RoutingGroupSources(remoteRuleSets = listOf(RemoteRuleSet("same", "https://example.org/a.srs", kind))),
        )
        val failure = assertThrows(IllegalArgumentException::class.java) {
            RoutingConfig(listOf(group("domain", RuleSetKind.DOMAIN), group("ip", RuleSetKind.IP)))
        }
        assertEquals("A remote rule-set identifier cannot refer to different definitions", failure.message)
        val matching = RoutingConfig(listOf(group("first", RuleSetKind.DOMAIN), group("second", RuleSetKind.DOMAIN)))
        assertEquals(2, matching.groups.size)
    }

    @Test
    fun `direct DNS needs every selector of an AND group to be decidable`() {
        val group = RoutingGroup(
            "mixed", "Mixed", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org"), ports = listOf(443)),
            dnsMode = RoutingDnsMode.DIRECT,
            matchAll = true,
        )
        val all = compile(RoutingConfig(listOf(group), privateDirect = false))
        val any = compile(RoutingConfig(listOf(group.copy(matchAll = false)), privateDirect = false))
        assertFalse(all.usesDirectDns)
        assertEquals(1, all.dnsRules.length())
        assertEquals("fake", all.dnsRules.getJSONObject(0).getString("server"))
        assertTrue(any.usesDirectDns)
        assertEquals("direct-dns", any.dnsRules.getJSONObject(0).getString("server"))
    }
}
