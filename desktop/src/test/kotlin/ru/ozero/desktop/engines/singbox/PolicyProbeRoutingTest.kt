package ru.ozero.desktop.engines.singbox

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopRegionProbeRules
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.LinuxPolicyTunReadiness
import ru.ozero.desktop.vpn.core.allowsProbe
import ru.ozero.desktop.vpn.routing.AvailableRoutingRuleSetFiles
import ru.ozero.desktop.vpn.routing.DesktopRoutingEngineOutbound
import ru.ozero.desktop.vpn.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RoutingRegionSelection

class PolicyProbeRoutingTest {
    private val active = "masque"
    private val a = PROBE_HOSTS.first()
    private val b = PROBE_HOSTS.last()
    private fun group(id: String, action: RoutingGroupAction, sources: RoutingGroupSources) =
        RoutingGroup(id, id, true, action, sources)
    private fun allowed(config: RoutingConfig) = PROBE_HOSTS.filter {
        publicHealthProbePolicy(config, active).allowsProbe(it, active)
    }

    @Test
    fun `Windows probe excludes domains whose DNS uses Direct`() {
        val rule = group("dns-direct", RoutingGroupAction.Auto, RoutingGroupSources(domains = listOf(a)))
            .copy(dnsMode = RoutingDnsMode.DIRECT)
        val config = RoutingConfig(groups = listOf(rule), privateDirect = false)
        val windows = publicHealthProbePolicy(config, active, requireProtectedDns = true)
        assertEquals(PROBE_HOSTS - a, PROBE_HOSTS.filter { windows.allowsProbe(it, active) })
        assertEquals(PROBE_HOSTS, allowed(config))
    }

    @Test
    fun `Windows final Direct remains unverified without an explicit engine rule`() {
        val config = RoutingConfig(finalAction = RoutingGroupAction.Direct)
        val windows = publicHealthProbePolicy(config, active, requireProtectedDns = true)
        assertTrue(PROBE_HOSTS.none { windows.allowsProbe(it, active) })
        assertEquals(PROBE_HOSTS, allowed(config))
        val explicit = group("selected", RoutingGroupAction.engine(active), RoutingGroupSources(domains = listOf(a)))
        val selected = publicHealthProbePolicy(config.copy(groups = listOf(explicit)), active, true)
        assertEquals(listOf(a), PROBE_HOSTS.filter { selected.allowsProbe(it, active) })
    }

    @Test
    fun `an explicit direct blocked or foreign route cannot supply a successful current engine check`() {
        for (action in listOf(RoutingGroupAction.Direct, RoutingGroupAction.Block, RoutingGroupAction.engine("warp"))) {
            val config = RoutingConfig(
                groups = listOf(group("first", action, RoutingGroupSources(domains = listOf(a)))),
                finalAction = RoutingGroupAction.Auto,
            )
            assertEquals(PROBE_HOSTS - a, allowed(config))
            val mine = group("mine", RoutingGroupAction.engine(active), RoutingGroupSources(domains = listOf(a)))
            val explicit = config.copy(
                groups = listOf(mine),
                finalAction = action.takeUnless { it == RoutingGroupAction.Direct } ?: RoutingGroupAction.Block,
            )
            assertEquals(listOf(a), allowed(explicit))
        }
    }

    @Test
    fun `first match wins and a possible SRS direct match is not assumed harmless`() {
        val first = group("first", RoutingGroupAction.Auto, RoutingGroupSources(domains = listOf(b)))
        val unknown = group("unknown", RoutingGroupAction.Direct, RoutingGroupSources(ipCidrs = listOf("192.0.2.0/24")))
        assertEquals(listOf(b), allowed(RoutingConfig(groups = listOf(first, unknown))))
        assertEquals(emptyList<String>(), allowed(RoutingConfig(groups = listOf(unknown, first))))
        assertEquals(PROBE_HOSTS, allowed(RoutingPresets.russia()))
        assertEquals(PROBE_HOSTS, allowed(RoutingConfig(finalAction = RoutingGroupAction.Direct)))
        assertEquals(emptyList<String>(), allowed(RoutingConfig(finalAction = RoutingGroupAction.Block)))
    }

    @Test
    fun `generated Direct regions block ambiguous HTTPS and explain an explicit safe rule`() = runBlocking {
        val engines = listOf("warp", "fptn", "urnetwork", "singbox", "byedpi", "opera", "masque", "gfvpn")
        val probe = LinuxPolicyTunReadiness(launch = { error("Ambiguous routes must not launch a probe") })
        for (country in listOf("RU", "CN", "DE")) {
            val regional = RoutingRegionSelection.select(RoutingPresets.russia(), country, directAllowed = true)
            for (engine in engines) {
                val projected = publicHealthProbePolicy(regional, engine)
                assertEquals(emptyList<String>(), PROBE_HOSTS.filter { projected.allowsProbe(it, engine) })
                val result = probe.verify(projected, engine) as LinuxPolicyProbeResult.Unavailable
                assertEquals(LinuxPolicyProbeResult.UnavailableKind.REGIONAL_RULE_AMBIGUOUS, result.kind)
                assertTrue(result.message.contains("Маршрутизация"))
                assertTrue(result.message.contains("ipapi.co"))
                assertTrue(result.message.contains("Текущий движок"))
                val explicit = group(
                    "explicit-health", RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf(REGION_PROBE_HOST)),
                )
                val chosen = regional.copy(groups = listOf(explicit) + regional.groups)
                assertEquals(
                    listOf(REGION_PROBE_HOST),
                    PROBE_HOSTS.filter { publicHealthProbePolicy(chosen, engine).allowsProbe(it, engine) },
                )
                for (action in listOf(RoutingGroupAction.Direct, RoutingGroupAction.Block)) {
                    val denied = chosen.copy(groups = listOf(explicit.copy(action = action)) + regional.groups)
                    assertEquals(
                        emptyList<String>(),
                        PROBE_HOSTS.filter { publicHealthProbePolicy(denied, engine).allowsProbe(it, engine) },
                    )
                }
                val foreign = chosen.copy(
                    groups = listOf(explicit.copy(action = RoutingGroupAction.engine("different"))) + regional.groups,
                )
                assertEquals(
                    emptyList<String>(),
                    PROBE_HOSTS.filter { publicHealthProbePolicy(foreign, engine).allowsProbe(it, engine) },
                )
            }
        }
    }

    @Test
    fun `explicit health domain compiles before region Direct for each selected engine`() {
        val region = RoutingRegionSelection.select(RoutingPresets.russia(), "RU", directAllowed = true)
        val explicit = group(
            "health-explicit", RoutingGroupAction.Auto, RoutingGroupSources(domains = listOf(REGION_PROBE_HOST)),
        )
        val config = region.copy(groups = listOf(explicit) + region.groups)
        for (engine in listOf("warp", "fptn", "urnetwork", "singbox", "byedpi", "opera", "masque", "gfvpn")) {
            val bridge = engine in setOf("warp", "fptn", "urnetwork")
            val compiled = RoutingConfigSingboxCompiler.compile(
                config = config,
                activeEngine = DesktopRoutingEngineOutbound("selected", isBridge = bridge),
                files = AvailableRoutingRuleSetFiles,
                fakeipServerTag = "fake",
                directDnsServerTag = "direct-dns",
                resolveServerTag = "resolve",
                probeHosts = PROBE_HOSTS,
            )
            val routes = (0 until compiled.routeRules.length()).map(compiled.routeRules::getJSONObject)
            val explicitIndex = routes.indexOfFirst { it.optJSONArray("domain")?.optString(0) == REGION_PROBE_HOST }
            val regionIndex = routes.indexOfFirst { it.optString("outbound") == "direct" && it.has("rule_set") }
            assertTrue(explicitIndex >= 0 && regionIndex > explicitIndex, engine)
            assertEquals("selected", routes[explicitIndex].getString("outbound"), engine)
            if (bridge) assertEquals("selected", routes[explicitIndex].getJSONArray("preferred_by").getString(0))
            val dns = (0 until compiled.dnsRules.length()).map(compiled.dnsRules::getJSONObject)
            assertEquals("fake", dns.first().getString("server"), engine)
        }
    }

    @Test
    fun `opted in regional rule preserves priorities and compiles all probe domains through active engine`() {
        val engines = listOf("warp", "fptn", "urnetwork", "singbox", "byedpi", "opera", "masque", "gfvpn")
        for (country in listOf("RU", "CN", "DE")) {
            val region = RoutingRegionSelection.select(RoutingPresets.russia(), country, directAllowed = true)
            val chosen = checkNotNull(DesktopRegionProbeRules.change(region, true))
            for (engine in engines) {
                val allowed = PROBE_HOSTS.filter { publicHealthProbePolicy(chosen, engine).allowsProbe(it, engine) }
                assertEquals(PROBE_HOSTS, allowed, "$country $engine")
                val compiled = RoutingConfigSingboxCompiler.compile(
                    config = chosen,
                    activeEngine = DesktopRoutingEngineOutbound(
                        "selected", isBridge = engine in setOf("warp", "fptn", "urnetwork"),
                    ),
                    files = AvailableRoutingRuleSetFiles,
                    fakeipServerTag = "fake",
                    directDnsServerTag = "direct-dns",
                    resolveServerTag = "resolve",
                    probeHosts = PROBE_HOSTS,
                )
                val routes = (0 until compiled.routeRules.length()).map(compiled.routeRules::getJSONObject)
                val rule = routes.first { it.optJSONArray("domain")?.optString(0) == PROBE_HOSTS.first() }
                assertEquals("selected", rule.getString("outbound"), engine)
                assertEquals(
                    PROBE_HOSTS,
                    (0 until rule.getJSONArray("domain").length()).map {
                        rule.getJSONArray("domain").getString(it)
                    },
                )
                val dns = (0 until compiled.dnsRules.length()).map(compiled.dnsRules::getJSONObject)
                val dnsRule = dns.firstOrNull { it.optJSONArray("domain")?.optString(0) == PROBE_HOSTS.first() }
                    ?: dns.last()
                assertEquals("fake", dnsRule.getString("server"), engine)
                assertEarlierRulesKeepPriority(chosen, engine)
            }
        }
    }

    private fun assertEarlierRulesKeepPriority(chosen: RoutingConfig, engine: String) {
        val earlierActions = listOf(
            RoutingGroupAction.Block, RoutingGroupAction.Direct, RoutingGroupAction.engine("different"),
        )
        for (action in earlierActions) {
            val early = group("earlier", action, RoutingGroupSources(domains = listOf(PROBE_HOSTS.first())))
            val guarded = chosen.copy(groups = listOf(early) + chosen.groups)
            val remaining = PROBE_HOSTS.filter {
                publicHealthProbePolicy(guarded, engine).allowsProbe(it, engine)
            }
            assertTrue(PROBE_HOSTS.first() !in remaining)
            assertTrue(remaining.size >= 2)
            val guardedRules = RoutingConfigSingboxCompiler.compile(
                config = guarded,
                activeEngine = DesktopRoutingEngineOutbound("selected"),
                engineOutbounds = mapOf("different" to DesktopRoutingEngineOutbound("other")),
                files = AvailableRoutingRuleSetFiles,
                fakeipServerTag = "fake",
                directDnsServerTag = "direct-dns",
                resolveServerTag = "resolve",
            ).routeRules
            val ordered = (0 until guardedRules.length()).map(guardedRules::getJSONObject)
            val matching = ordered.filter { it.optJSONArray("domain")?.optString(0) == PROBE_HOSTS.first() }
            val expected = when (action) {
                RoutingGroupAction.Block -> "block"
                RoutingGroupAction.Direct -> "direct"
                else -> "other"
            }
            assertEquals(expected, matching.first().getString("outbound"))
            assertEquals("selected", matching.last().getString("outbound"))
        }
    }

    @Test
    fun `modified region and earlier blocking rule do not receive a misleading regional hint`() = runBlocking {
        val region = RoutingRegionSelection.select(RoutingConfig(), "RU", directAllowed = true)
        val modified = region.copy(groups = region.groups.map { it.copy(name = "custom") })
        val blocked = region.copy(
            groups = listOf(group("block", RoutingGroupAction.Block, RoutingGroupSources(domains = listOf(a)))) +
                region.groups,
        )
        val probe = LinuxPolicyTunReadiness(launch = { error("No probe should be launched") })
        for (config in listOf(modified, blocked)) {
            val projected = publicHealthProbePolicy(config, "urnetwork")
            assertEquals(emptyList<String>(), PROBE_HOSTS.filter { projected.allowsProbe(it, "urnetwork") })
            val result = probe.verify(projected, "urnetwork") as LinuxPolicyProbeResult.Unavailable
            assertEquals("Правила маршрутизации не позволяют проверить доступ в интернет.", result.message)
        }
    }
}
