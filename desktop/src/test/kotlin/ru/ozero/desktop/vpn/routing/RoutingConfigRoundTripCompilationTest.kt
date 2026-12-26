package ru.ozero.desktop.vpn.routing

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler as SharedRoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingRegionSelection
import ru.ozero.shared.routingui.RuleSetKind

class RoutingConfigRoundTripCompilationTest {
    @TempDir
    lateinit var root: Path

    private val engine = RoutingEngineOutbound("engine")
    private val ipv6 = requireNotNull(DesktopRoutingConfigJson.canonicalCidr("2001:db8::/32"))
    private val missing = RemoteRuleSet("missing", "https://example.org/missing.srs", RuleSetKind.IP)
    private val unavailable = RoutingGroup(
        "missing", "Missing", false, RoutingGroupAction.Direct,
        RoutingGroupSources(remoteRuleSets = listOf(missing)),
    )
    private val ip = RoutingGroup(
        "ip", "IPv6", true, RoutingGroupAction.Block,
        RoutingGroupSources(ipCidrs = listOf(ipv6)),
    )
    private val app = RoutingGroup(
        "app", "App", true, RoutingGroupAction.Auto,
        RoutingGroupSources(processNames = listOf("org.example.app")),
    )
    private val domain = RoutingGroup(
        "domain", "Domain", true, RoutingGroupAction.Auto,
        RoutingGroupSources(domains = listOf("example.org")),
        dnsMode = RoutingDnsMode.DIRECT,
    )
    private val config = RoutingConfig(
        listOf(unavailable, ip, app, domain),
        privateDirect = false,
        dnsProvider = DnsProvider.QUAD9,
    )

    private fun compile(config: RoutingConfig, android: Boolean = false) = SharedRoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = engine,
        files = RoutingRuleSetFiles.None,
        fakeipServerTag = "fake",
        directDnsServerTag = "direct-dns",
        resolveServerTag = "real-dns",
        android = android,
    )

    @Test
    fun `saved order preserves IPv6 routing and conservative DNS on both platforms`() {
        val restored = DesktopRoutingConfigJson.fromJson(DesktopRoutingConfigJson.toJson(config))
        assertEquals(config, restored)
        val desktop = compile(restored)
        val routes = desktop.routeRules
        assertEquals("resolve", routes.getJSONObject(0).getString("action"))
        assertEquals("real-dns", routes.getJSONObject(0).getString("server"))
        assertEquals(ipv6, routes.getJSONObject(1).getJSONArray("ip_cidr").getString(0))
        assertEquals("block", routes.getJSONObject(1).getString("outbound"))
        assertEquals("org.example.app", routes.getJSONObject(2).getJSONArray("process_name").getString(0))
        assertEquals("example.org", routes.getJSONObject(3).getJSONArray("domain").getString(0))
        assertEquals("fake", desktop.dnsRules.getJSONObject(0).getString("server"))
        assertFalse(desktop.usesDirectDns)
        assertTrue(desktop.ruleSets.length() == 0)

        val android = compile(restored, android = true)
        assertEquals(ipv6, android.routeRules.getJSONObject(0).getJSONArray("ip_cidr").getString(0))
        assertEquals("org.example.app", android.routeRules.getJSONObject(1).getJSONArray("package_name").getString(0))
        assertFalse(android.usesDirectDns)
    }

    @Test
    fun `enabling an unavailable list fails after reload and reordering changes DNS eligibility`() {
        val enabled = config.copy(groups = listOf(unavailable.copy(enabled = true), ip, app, domain))
        val restored = DesktopRoutingConfigJson.fromJson(DesktopRoutingConfigJson.toJson(enabled))
        for (android in listOf(false, true)) {
            assertThrows(IllegalArgumentException::class.java) { compile(restored, android) }
        }
        val reordered = compile(config.copy(groups = listOf(domain, ip, app, unavailable)))
        assertTrue(reordered.usesDirectDns)
        assertEquals("direct-dns", reordered.dnsRules.getJSONObject(0).getString("server"))
        assertEquals("fake", reordered.dnsRules.getJSONObject(1).getString("server"))
        assertEquals("example.org", reordered.routeRules.getJSONObject(1).getJSONArray("domain").getString(0))
    }

    @Test
    fun `saved ordered policy compiles consistently for every selectable active engine`() {
        val first = RoutingGroup(
            "first", "First", true, RoutingGroupAction.Block,
            RoutingGroupSources(domainSuffixes = listOf("example.org")),
        )
        val second = RoutingGroup(
            "second", "Second", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("www.example.org")),
        )
        val store = DesktopRoutingPolicyStore(root.resolve("shared-policy.json"))
        for (privateDirect in listOf(false, true)) {
            for (groups in listOf(listOf(first, second), listOf(second, first))) {
                val policy = RoutingConfig(groups, privateDirect = privateDirect)
                store.saveConfig(policy)
                val restored = store.loadConfig("Linux")
                assertEquals(policy, restored)
                for (id in DESKTOP_SELECTABLE_ENGINE_IDS) {
                    val compiled = SharedRoutingConfigSingboxCompiler.compile(
                        config = restored,
                        activeEngine = RoutingEngineOutbound("active-${id.lowercase()}"),
                        fakeipServerTag = "fake",
                        directDnsServerTag = "direct-dns",
                        resolveServerTag = "real-dns",
                    )
                    val rules = (0 until compiled.routeRules.length()).map(compiled.routeRules::getJSONObject)
                    val ordered = rules.filter { it.has("domain") || it.has("domain_suffix") }
                    assertEquals(2, ordered.size, id)
                    assertEquals(
                        groups.map {
                            if (it.action == RoutingGroupAction.Block) "block" else "active-${id.lowercase()}"
                        },
                        ordered.map { it.getString("outbound") },
                        id,
                    )
                    assertEquals(privateDirect, rules.any { it.optBoolean("ip_is_private") }, id)
                    assertEquals("active-${id.lowercase()}", compiled.finalTag, id)
                }
            }
        }
    }

    @Test
    fun `fresh Linux Russia preset routes two selected countries direct and fallback through engine`() {
        val cleanStore = DesktopRoutingPolicyStore(root.resolve("routing.json"))
        val defaultConfig = cleanStore.loadConfig("Linux")
        for (country in listOf("CA", "DE")) {
            val config = RoutingRegionSelection.select(defaultConfig, country, directAllowed = true)
            val regionRemote = config.groups.last().sources.remoteRuleSets.single()
            val compiled = SharedRoutingConfigSingboxCompiler.compile(
                config = config,
                activeEngine = engine,
                files = object : RoutingRuleSetFiles {
                    override fun catalogPath(entry: ru.ozero.shared.routingui.RuleSetEntry): String =
                        "/rulesets/${entry.fileName}"

                    override fun remotePath(remote: RemoteRuleSet): String = "/rulesets/${remote.id}.srs"
                },
                fakeipServerTag = "fake",
                directDnsServerTag = "direct-dns",
                resolveServerTag = "real-dns",
            )
            val regionRule = (0 until compiled.routeRules.length())
                .map(compiled.routeRules::getJSONObject)
                .first { rule ->
                    rule.optJSONArray("rule_set")?.let { tags ->
                        (0 until tags.length()).any { tags.getString(it) == regionRemote.tag }
                    } == true
                }

            assertEquals(country.lowercase(), regionRemote.id.removePrefix("region-geoip-"))
            assertEquals("direct", regionRule.getString("outbound"))
            assertEquals(
                "engine",
                compiled.routeRules.getJSONObject(compiled.routeRules.length() - 1).getString("outbound"),
            )
            assertEquals(RoutingGroupAction.Auto, config.finalAction)
        }
    }
}
