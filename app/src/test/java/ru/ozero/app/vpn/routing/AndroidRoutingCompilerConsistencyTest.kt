package ru.ozero.app.vpn.routing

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

class AndroidRoutingCompilerConsistencyTest {
    @Test
    fun `enabled group cannot become a catch all when its selectors are cleared`() {
        val domains = mutableListOf("example.org")
        val group = RoutingGroup(
            "domain", "Domain", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = domains),
        )
        val config = RoutingConfig(groups = listOf(group), privateDirect = false)
        domains.clear()

        val error = assertFailsWith<IllegalArgumentException> { compile(config, RoutingRuleSetFiles.None) }
        assertEquals("An enabled routing group has no selectors", error.message)
    }

    @Test
    fun `shared rule set keeps one definition and rejects inconsistent file paths`() {
        val remote = RemoteRuleSet("shared", "https://example.org/shared.srs", RuleSetKind.DOMAIN)
        val sources = RoutingGroupSources(remoteRuleSets = listOf(remote))
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup("first", "First", true, RoutingGroupAction.Block, sources),
                RoutingGroup("second", "Second", true, RoutingGroupAction.Auto, sources),
            ),
            privateDirect = false,
        )
        fun files(paths: Iterator<String>) = object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry): String? = null
            override fun remotePath(remote: RemoteRuleSet): String = paths.next()
        }

        val compiled = compile(config, files(listOf("/rules/shared.srs", "/rules/shared.srs").iterator()))
        assertEquals(1, compiled.ruleSets.length())
        assertEquals(remote.tag, compiled.ruleSets.getJSONObject(0).getString("tag"))
        val error = assertFailsWith<IllegalArgumentException> {
            compile(config, files(listOf("/rules/first.srs", "/rules/second.srs").iterator()))
        }
        assertEquals("Rule-set tags must have unique definitions", error.message)
    }

    private fun compile(config: RoutingConfig, files: RoutingRuleSetFiles) =
        RoutingConfigSingboxCompiler.compile(
            config = config,
            activeEngine = RoutingEngineOutbound("proxy"),
            files = files,
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            android = true,
        )
}
