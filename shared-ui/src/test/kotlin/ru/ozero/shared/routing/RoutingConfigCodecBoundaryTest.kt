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
