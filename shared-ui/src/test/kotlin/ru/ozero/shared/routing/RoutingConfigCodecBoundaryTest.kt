package ru.ozero.shared.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class RoutingConfigCodecBoundaryTest {
    private val group = RoutingGroup(
        "group", "Group", true, RoutingGroupAction.Block,
        RoutingGroupSources(
            domains = listOf("example.org"),
            ipCidrs = listOf("192.0.2.0/24"),
            ports = listOf(443),
        ),
    )
    private val config = RoutingConfig(groups = listOf(group))

    @Test
    fun `selector parsing distinguishes host punctuation and keeps the first equal IPv6 zero run`() {
        assertEquals(true, RoutingHostname.isValidAscii("a-b.example"))
        assertEquals(false, RoutingHostname.isValidAscii("a_b.example"))
        assertEquals("2001::1:0:0:2:3", RoutingAddresses.ip("2001:0:0:1:0:0:2:3").literal)
        assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.ip("192..2.1") }
    }

    @Test
    fun `rejects unknown fields versions and mistyped values`() {
        val source = RoutingConfigCodec.toJson(config)
        assertEquals(config, RoutingConfigCodec.fromJson(source))
        fun mutate(change: JSONObject.() -> Unit) = JSONObject(source).apply(change).toString()
        val invalid = listOf(
            "{",
            mutate { put("version", 4) },
            mutate { put("version", "3") },
            mutate { put("extra", true) },
            mutate { put("groups", JSONObject()) },
            mutate { getJSONArray("groups").put("invalid") },
            mutate { getJSONArray("groups").getJSONObject(0).put("enabled", "true") },
            mutate { getJSONArray("groups").getJSONObject(0).put("dnsMode", "UNKNOWN") },
            mutate {
                getJSONArray("groups").getJSONObject(0).getJSONObject("sources").put("ports", JSONArray().put(443.5))
            },
            mutate {
                getJSONArray("groups").getJSONObject(0).getJSONObject("sources").put("domains", JSONArray().put(42))
            },
            mutate { getJSONObject("final").put("kind", "ENGINE").put("engineId", "masterdns") },
        )
        for (json in invalid) {
            assertThrows(IllegalArgumentException::class.java) { RoutingConfigCodec.fromJson(json) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoutingConfigCodec.fromJson(" ".repeat(RoutingConfigCodec.MAX_JSON_BYTES + 1))
        }
    }

    @Test
    fun `rejects noncanonical selectors and unsafe process paths`() {
        for (sources in listOf(
            group.sources.copy(domains = listOf("EXAMPLE.ORG")),
            group.sources.copy(domainSuffixes = listOf("example.org.")),
            group.sources.copy(ipCidrs = listOf("192.0.2.1/24")),
            group.sources.copy(domainKeywords = listOf("two words")),
            group.sources.copy(domainRegexes = listOf("(")),
            group.sources.copy(domainRegexes = listOf("a".repeat(513))),
            group.sources.copy(processNames = listOf("dir/app")),
            group.sources.copy(processPaths = listOf("relative/app")),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                RoutingConfigCodec.toJson(config.copy(groups = listOf(group.copy(sources = sources))))
            }
        }
        RoutingConfigCodec.validateGroup(
            group.copy(sources = group.sources.copy(processPaths = listOf("/usr/bin/app", "C:\\Apps\\app.exe"))),
        )
    }
}

class RoutingConfigCodecMalformedFieldsTest {
    @Test
    fun `rejects invalid object and remote list fields`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "group", "Group", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        val source = RoutingConfigCodec.toJson(config)
        val changes = listOf<(JSONObject) -> Unit>(
            { it.put("final", "direct") },
            { it.put("privateDirect", "true") },
            { it.put("dnsProvider", 123) },
            { it.getJSONArray("groups").getJSONObject(0).put("id", 1) },
            { it.getJSONArray("groups").getJSONObject(0).put("action", false) },
            { it.getJSONArray("groups").getJSONObject(0).put("sources", false) },
            {
                it.getJSONArray("groups").getJSONObject(0).getJSONObject("sources")
                    .put("remoteRuleSets", JSONArray().put("invalid"))
            },
            {
                it.getJSONArray("groups").getJSONObject(0).getJSONObject("sources")
                    .put("remoteRuleSets", JSONArray().put(JSONObject().put("id", "remote")))
            },
        )
        for (change in changes) {
            val json = JSONObject(source)
            change(json)
            assertThrows(IllegalArgumentException::class.java) { RoutingConfigCodec.fromJson(json.toString()) }
        }
    }

    @Test
    fun `invalid selectors are rejected on serialization`() {
        val sources = listOf(
            RoutingGroupSources(domains = listOf(".example.org")),
            RoutingGroupSources(domains = listOf("example.org.")),
            RoutingGroupSources(domains = listOf("192.0.2.1")),
            RoutingGroupSources(domainSuffixes = listOf("Example.org")),
            RoutingGroupSources(ipCidrs = listOf("1.2.3.4")),
            RoutingGroupSources(domainKeywords = listOf("a\tb")),
            RoutingGroupSources(processNames = listOf("usr/bin/app")),
            RoutingGroupSources(processPaths = listOf("usr/bin/app")),
            RoutingGroupSources(processPaths = listOf("/usr/\u0001bin/app")),
        )
        for (source in sources) {
            assertThrows(IllegalArgumentException::class.java) {
                val group = RoutingGroup("group", "Group", true, RoutingGroupAction.Auto, source)
                RoutingConfigCodec.toJson(RoutingConfig(groups = listOf(group)))
            }
        }
        assertEquals("2001:db8::1/128", RoutingConfigCodec.canonicalCidr("2001:db8::1"))
    }

    @Test
    fun `selector validation rejects malformed domains CIDRs and process selectors`() {
        val sources = listOf(
            RoutingGroupSources(domains = listOf("a..example")),
            RoutingGroupSources(domains = listOf("-bad.example")),
            RoutingGroupSources(domainKeywords = listOf("x\u007fy")),
            RoutingGroupSources(ipCidrs = listOf("192.0.2.0/33")),
            RoutingGroupSources(ipCidrs = listOf("2001:db8::/129")),
            RoutingGroupSources(processNames = listOf("bad\\name")),
            RoutingGroupSources(processPaths = listOf("C:relative")),
            RoutingGroupSources(processPaths = listOf("/bad\u007fpath")),
        )
        for (source in sources) {
            val group = RoutingGroup("group", "Group", true, RoutingGroupAction.Auto, source)
            assertThrows(IllegalArgumentException::class.java) { RoutingConfigCodec.validateGroup(group) }
        }
    }

    @Test
    fun `serialization rejects a valid policy whose encoded JSON exceeds the byte limit`() {
        val domains = (0 until 128).map { "${"a".repeat(38)}$it.example.org" }
        val groups = (0 until 128).map { index ->
            RoutingGroup(
                "g$index", "Group", true, RoutingGroupAction.Auto,
                RoutingGroupSources(domains = domains),
            )
        }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            RoutingConfigCodec.toJson(RoutingConfig(groups = groups))
        }
        assertEquals("Routing policy JSON exceeds the size limit", failure.message)
    }
}
