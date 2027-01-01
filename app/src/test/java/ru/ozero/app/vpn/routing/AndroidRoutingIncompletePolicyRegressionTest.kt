package ru.ozero.app.vpn.routing

import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class AndroidRoutingIncompletePolicyRegressionTest {
    private val domainSet = RemoteRuleSet("shared", "https://example.org/shared.srs", RuleSetKind.DOMAIN)
    private val files = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry): String = "/rules/${entry.fileName}"
        override fun remotePath(remote: RemoteRuleSet): String = "/rules/${remote.id}.srs"
    }

    @Test
    fun `missing second list rejects entire policy until every dependency is available`() {
        val missing = RemoteRuleSet("missing", "https://example.org/missing.srs", RuleSetKind.IP)
        val group = RoutingGroup(
            "both", "Both", true, RoutingGroupAction.Block,
            RoutingGroupSources(remoteRuleSets = listOf(domainSet, missing), domains = listOf("example.org")),
        )
        val config = RoutingConfig(groups = listOf(group), privateDirect = false)
        val partial = object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry): String? = null
            override fun remotePath(remote: RemoteRuleSet): String? =
                if (remote.id == domainSet.id) "/rules/shared.srs" else null
        }
        val input = """{"route":{},"dns":{"servers":[]},"outbounds":[]}"""
        val error = assertFailsWith<IllegalArgumentException> {
            applyAndroidRouting(input, config, partial, ipv6Enabled = true)
        }
        assertEquals("An enabled routing group requires unavailable rule-sets", error.message)

        val result = JSONObject(applyAndroidRouting(input, config, files, ipv6Enabled = true))
        val route = result.getJSONObject("route")
        val sets = route.getJSONArray("rule_set")
        assertEquals(2, sets.length())
        assertEquals(domainSet.tag, sets.getJSONObject(0).getString("tag"))
        assertEquals(missing.tag, sets.getJSONObject(1).getString("tag"))
        val rules = route.getJSONArray("rules")
        val setRule = (0 until rules.length()).map(rules::getJSONObject).single { it.has("rule_set") }
        assertEquals("reject", setRule.getString("action"))
        assertEquals(2, setRule.getJSONArray("rule_set").length())
    }

    @Test
    fun `mutated catalog reference cannot silently omit a blocking rule`() {
        val catalogIds = mutableListOf("geoip:telegram")
        val group = RoutingGroup(
            "catalog", "Catalog", true, RoutingGroupAction.Block,
            RoutingGroupSources(ruleSets = catalogIds, domains = listOf("example.org")),
        )
        val config = RoutingConfig(groups = listOf(group), privateDirect = false)
        catalogIds[0] = "unknown:missing"
        assertFailsWith<IllegalStateException> { compile(config) }
        catalogIds[0] = "geoip:telegram"
        val compiled = compile(config)
        assertEquals(1, compiled.ruleSets.length())
        assertEquals("block", compiled.routeRules.getJSONObject(0).getString("outbound"))
    }

    @Test
    fun `same rule set tag cannot change kind after policy construction`() {
        val secondSets = mutableListOf(domainSet)
        val first = RoutingGroup(
            "first", "First", true, RoutingGroupAction.Block,
            RoutingGroupSources(remoteRuleSets = listOf(domainSet)),
        )
        val second = RoutingGroup(
            "second", "Second", true, RoutingGroupAction.Auto,
            RoutingGroupSources(remoteRuleSets = secondSets),
        )
        val config = RoutingConfig(groups = listOf(first, second), privateDirect = false)
        secondSets[0] = domainSet.copy(kind = RuleSetKind.IP)
        val error = assertFailsWith<IllegalArgumentException> { compile(config) }
        assertEquals("Rule-set tags must have unique definitions", error.message)
        secondSets[0] = domainSet
        val compiled = compile(config)
        assertEquals(1, compiled.ruleSets.length())
        assertEquals(2, compiled.routeRules.length() - 1)
        assertFalse(compiled.usesDirectDns)
    }

    private fun compile(config: RoutingConfig) = RoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = RoutingEngineOutbound("proxy"),
        files = files,
        fakeipServerTag = "fake",
        directDnsServerTag = "direct-dns",
        android = true,
    )
}
