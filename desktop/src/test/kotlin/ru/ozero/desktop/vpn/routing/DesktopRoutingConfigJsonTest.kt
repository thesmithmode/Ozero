package ru.ozero.desktop.vpn.routing

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RuleSetKind

class DesktopRoutingConfigJsonTest {
    private val full = RoutingGroup(
        id = "all",
        name = "Все виды",
        enabled = true,
        action = RoutingGroupAction.engine("warp"),
        dnsMode = RoutingDnsMode.DIRECT,
        sources = RoutingGroupSources(
            ruleSets = listOf("geosite:telegram", "karing:geoip:malware"),
            remoteRuleSets = listOf(RemoteRuleSet("mine", "https://example.com/mine.srs", RuleSetKind.IP)),
            domains = listOf("example.com"),
            domainSuffixes = listOf("example.org"),
            domainKeywords = listOf("tracker"),
            domainRegexes = listOf("^ads\\..*"),
            ipCidrs = listOf("10.0.0.0/8"),
            ports = listOf(443),
            portRanges = listOf("1000:2000"),
            networks = listOf(RoutingNetwork.UDP),
            protocols = listOf("quic"),
            processNames = listOf("curl"),
            processPaths = listOf("/usr/bin/wget"),
            userIds = listOf(0),
        ),
    )

    @Test
    fun `v3 round-trips every field`() {
        val config =
            RoutingConfig(
                groups = listOf(full, RoutingPresets.russia().groups.first()),
                finalAction = RoutingGroupAction.Block,
                privateDirect = false,
            )
        val json = DesktopRoutingConfigJson.toJson(config)
        assertEquals(3, JSONObject(json).getInt("version"))
        assertEquals(config, DesktopRoutingConfigJson.fromJson(json))
        val preset = RoutingPresets.russia()
        assertEquals(preset, DesktopRoutingConfigJson.fromJson(DesktopRoutingConfigJson.toJson(preset)))
    }

    @Test
    fun `DNS provider round trips and older policies retain engine DNS`() {
        val config = RoutingConfig(groups = listOf(full), dnsProvider = DnsProvider.QUAD9)
        val root = JSONObject(DesktopRoutingConfigJson.toJson(config))
        assertEquals(config, DesktopRoutingConfigJson.fromJson(root.toString()))
        root.remove("dnsProvider")
        assertEquals(DnsProvider.ENGINE, DesktopRoutingConfigJson.fromJson(root.toString()).dnsProvider)
        root.put("dnsProvider", "UNKNOWN")
        assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.fromJson(root.toString()) }
    }

    @Test
    fun `removed engine is rejected even in disabled groups and final action`() {
        val config = RoutingConfig(groups = listOf(full.copy(enabled = false)))
        val root = JSONObject(DesktopRoutingConfigJson.toJson(config))
        val removed = JSONObject().put("kind", "ENGINE").put("engineId", "MasterDNS")
        root.getJSONArray("groups").getJSONObject(0).put("action", removed)
        assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.fromJson(root.toString()) }
        root.getJSONArray("groups").getJSONObject(0).put("action", JSONObject().put("kind", "AUTO"))
        root.put("final", removed)
        assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.fromJson(root.toString()) }
    }

    @Test
    fun `v2 file migrates to ordered groups with AND semantics`() {
        val v2 = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            defaultEngineId = "warp",
            rules = listOf(
                DesktopRoutingRule(
                    id = "low",
                    priority = 1,
                    enabled = true,
                    domains = listOf("a.ru"),
                    action = DesktopRoutingAction.DIRECT,
                ),
                DesktopRoutingRule(
                    id = "high", priority = 7, enabled = true,
                    processNames = listOf(
                        "curl",
                    ),
                    ipCidrs = listOf("1.0.0.0/8"),
                    action = DesktopRoutingAction.ENGINE, engineId = "masque", matchMode = DesktopRoutingMatchMode.ANY,
                ),
                DesktopRoutingRule(
                    id = "placeholder", priority = 0, enabled = false, processNames = listOf("ozero-new-rule.exe"),
                    action = DesktopRoutingAction.BLOCK,
                ),
            ),
        )
        val config = DesktopRoutingConfigJson.fromJson(DesktopRoutingPolicyJson.toJson(v2))
        assertEquals(listOf("high", "low", "placeholder"), config.groups.map { it.id })
        assertEquals(RoutingGroupAction.engine("warp"), config.finalAction)
        assertFalse(config.privateDirect)
        val high = config.groups[0]
        assertEquals(RoutingGroupAction.engine("masque"), high.action)
        assertFalse(high.matchAll)
        assertEquals(listOf("curl"), high.sources.processNames)
        assertEquals(listOf("1.0.0.0/8"), high.sources.ipCidrs)
        assertTrue(config.groups[1].matchAll)
        assertEquals(RoutingGroupAction.Direct, config.groups[1].action)
        assertTrue(config.groups[2].sources.isEmpty(), "N-21 placeholder must not survive migration")
        assertEquals(RoutingGroupAction.Block, config.groups[2].action)
        assertEquals(
            RoutingGroupAction.Auto,
            DesktopRoutingConfigJson.fromLegacy(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            ).finalAction,
        )
    }

    @Test
    fun `v1 file migrates too`() {
        val v1 = """{"version":1,"defaultAction":"DIRECT","rules":[{"id":"r","priority":1,"enabled":true,"processNames":[],
            "processPaths":[],"domains":["a.ru"],"domainSuffixes":[],"ipCidrs":[],"action":"BLOCK"}]}"""
        val config = DesktopRoutingConfigJson.fromJson(v1)
        assertEquals(RoutingGroupAction.Direct, config.finalAction)
        assertEquals(RoutingGroupAction.Block, config.groups.single().action)
    }

    @Test
    fun `rejects malformed documents`() {
        val good = JSONObject(DesktopRoutingConfigJson.toJson(RoutingConfig(groups = listOf(full))))
        fun bad(mutate: (JSONObject) -> Unit) {
            val copy = JSONObject(good.toString())
            mutate(copy)
            assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.fromJson(copy.toString()) }
        }
        val group = { o: JSONObject -> o.getJSONArray("groups").getJSONObject(0) }
        val sources = { o: JSONObject -> group(o).getJSONObject("sources") }
        assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.fromJson("{") }
        assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.fromJson("x".repeat(600_000)) }
        bad { it.put("version", 4) }
        bad { it.put("version", "3") }
        bad { it.put("extra", 1) }
        bad { it.put("groups", "x") }
        bad { it.put("privateDirect", "yes") }
        bad { it.getJSONArray("groups").put(0, "x") }
        bad { group(it).put("extra", true) }
        bad { group(it).put("dnsMode", "SOMETIMES") }
        bad { group(it).put("action", JSONObject().put("kind", "AUTO").put("engineId", "warp")) }
        bad { group(it).put("action", JSONObject().put("kind", "ENGINE")) }
        bad { group(it).put("action", "x") }
        bad { group(it).put("name", 5) }
        bad { sources(it).remove("ports") }
        bad { sources(it).put("ports", org.json.JSONArray().put("443")) }
        bad { sources(it).put("domains", org.json.JSONArray().put(1)) }
        bad { sources(it).put("domains", org.json.JSONArray().put("Example.COM")) }
        bad { sources(it).put("domainSuffixes", org.json.JSONArray().put("1.2.3.4")) }
        bad { sources(it).put("ipCidrs", org.json.JSONArray().put("10.0.0.1/8")) }
        bad { sources(it).put("domainKeywords", org.json.JSONArray().put("a b")) }
        bad { sources(it).put("domainRegexes", org.json.JSONArray().put("([")) }
        bad { sources(it).put("domainRegexes", org.json.JSONArray().put("a".repeat(513))) }
        bad { sources(it).put("processNames", org.json.JSONArray().put("a/b")) }
        bad { sources(it).put("processPaths", org.json.JSONArray().put("relative")) }
        bad { sources(it).put("networks", org.json.JSONArray().put("SCTP")) }
        bad { sources(it).put("remoteRuleSets", org.json.JSONArray().put("x")) }
        bad {
            sources(
                it,
            ).put(
                "remoteRuleSets",
                org.json.JSONArray().put(JSONObject().put("id", "a").put("url", "https://e.com/a.srs")),
            )
        }
        bad { group(it).put("sources", "x") }
    }

    @Test
    fun `encoder validates desktop strictness`() {
        val badDomain = full.copy(sources = full.sources.copy(domains = listOf("UPPER.com")))
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingConfigJson.toJson(RoutingConfig(groups = listOf(badDomain)))
        }
        val huge = RoutingConfig(
            groups = (0 until 256).map { i ->
                full.copy(
                    id = "g$i",
                    sources = RoutingGroupSources(
                        domainKeywords = (0 until 128).map {
                            "k$it-$i-padding-padding"
                        }
                    )
                )
            },
        )
        assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.toJson(huge) }
    }

    @Test
    fun `canonicalises user input`() {
        assertEquals("example.com", DesktopRoutingConfigJson.canonicalDomain(" .Example.COM. "))
        assertNull(DesktopRoutingConfigJson.canonicalDomain("1.2.3.4"))
        assertNull(DesktopRoutingConfigJson.canonicalDomain("bad domain"))
        assertEquals("1.2.3.4/32", DesktopRoutingConfigJson.canonicalCidr("1.2.3.4"))
        assertEquals("2001:db8::1/128", DesktopRoutingConfigJson.canonicalCidr("2001:db8::1"))
        assertEquals("10.0.0.0/8", DesktopRoutingConfigJson.canonicalCidr("10.0.0.0/8"))
        assertNull(DesktopRoutingConfigJson.canonicalCidr("nope"))
    }
}
