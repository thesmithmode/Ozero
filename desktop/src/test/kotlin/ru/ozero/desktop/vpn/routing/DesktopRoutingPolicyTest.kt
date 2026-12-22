package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.json.JSONObject

class DesktopRoutingPolicyTest {
    @Test
    fun `JSON import rejects fractional and overflowing versions before integer conversion`() {
        for (version in listOf("2.5", "-2147483649", "2147483648", "1e400")) {
            val json = """{"version":$version,"defaultAction":"DIRECT","groups":[]}"""
            val failure = assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutingPolicyJson.fromJson(json)
            }
            assertEquals("Routing policy integer field is invalid", failure.message)
        }
    }

    @Test
    fun `versioned JSON round trips canonical selectors and ordered rules`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            defaultEngineId = "WARP",
            rules = listOf(
                DesktopRoutingRule(
                    id = "browser",
                    priority = 10,
                    enabled = true,
                    processNames = listOf("browser.exe"),
                    processPaths = listOf("C:\\Apps\\Browser\\browser.exe"),
                    domains = listOf("example.org"),
                    domainSuffixes = listOf("media.example.org"),
                    ipCidrs = listOf("192.0.2.0/24"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "WARP",
                ),
            ),
        )

        val restored = DesktopRoutingPolicyJson.fromJson(DesktopRoutingPolicyJson.toJson(policy))

        assertEquals(policy, restored)
        assertEquals("WARP", restored.defaultEngineId)
        assertEquals("192.0.2.0/24", restored.rules.single().ipCidrs.single())
    }

    @Test
    fun `JSON preserves action and match choices when engine mappings are implicit`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            rules = listOf(
                rule(
                    id = "selected-engine",
                    processNames = listOf("browser.exe"),
                    action = DesktopRoutingAction.ENGINE,
                    matchMode = DesktopRoutingMatchMode.ANY,
                ),
                rule(
                    id = "direct",
                    domains = listOf("example.org"),
                    action = DesktopRoutingAction.DIRECT,
                ),
                rule(
                    id = "blocked",
                    ipCidrs = listOf("2001:db8::/32"),
                    action = DesktopRoutingAction.BLOCK,
                    matchMode = DesktopRoutingMatchMode.ANY,
                ),
            ),
        )

        val json = JSONObject(DesktopRoutingPolicyJson.toJson(policy))
        val groups = json.getJSONArray("groups")

        assertFalse(json.has("defaultEngineId"))
        assertFalse(groups.getJSONObject(0).has("engineId"))
        assertEquals("ANY", groups.getJSONObject(0).getString("matchMode"))
        assertEquals("DIRECT", groups.getJSONObject(1).getString("action"))
        assertEquals("ALL", groups.getJSONObject(1).getString("matchMode"))
        assertEquals("BLOCK", groups.getJSONObject(2).getString("action"))
        assertEquals("ANY", groups.getJSONObject(2).getString("matchMode"))
        assertEquals(policy, DesktopRoutingPolicyJson.fromJson(json.toString()))
    }

    @Test
    fun `JSON import rejects unsupported versions unknown keys invalid types and oversized data`() {
        val json = DesktopRoutingPolicyJson.toJson(emptyPolicy())

        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicyJson.fromJson(json.replace("\"version\": 2", "\"version\": 3"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicyJson.fromJson(json.replace("\"groups\": []", "\"groups\": [], \"extra\": true"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicyJson.fromJson(json.replace("\"defaultAction\": \"DIRECT\"", "\"defaultAction\": 1"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicyJson.fromJson(" ".repeat(DesktopRoutingPolicyJson.MAX_JSON_BYTES + 1))
        }
    }

    @Test
    fun `rule validation rejects empty selectors invalid paths domains and networks`() {
        assertThrows(IllegalArgumentException::class.java) {
            rule(processNames = emptyList(), action = DesktopRoutingAction.DIRECT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            rule(processPaths = listOf("relative/program"), action = DesktopRoutingAction.DIRECT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            rule(domains = listOf("*.example.org"), action = DesktopRoutingAction.DIRECT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            rule(ipCidrs = listOf("example.org/24"), action = DesktopRoutingAction.DIRECT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            rule(processNames = listOf("app", "app"), action = DesktopRoutingAction.DIRECT)
        }
    }

    @Test
    fun `compiler sorts priority stably omits disabled rules and emits route actions`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.BLOCK,
            rules = listOf(
                rule(
                    id = "first",
                    priority = 5,
                    processNames = listOf("one.exe"),
                    action = DesktopRoutingAction.DIRECT,
                ),
                rule(
                    id = "disabled",
                    priority = 99,
                    enabled = false,
                    processNames = listOf("off.exe"),
                    action = DesktopRoutingAction.BLOCK,
                ),
                rule(id = "high", priority = 10, domains = listOf("example.org"), action = DesktopRoutingAction.ENGINE),
                rule(
                    id = "second",
                    priority = 5,
                    ipCidrs = listOf("203.0.113.0/24"),
                    action = DesktopRoutingAction.BLOCK,
                ),
            ),
        )

        val compiled = DesktopRoutingPolicySingboxCompiler.compile(
            policy = policy,
            activeEngine = DesktopRoutingEngineOutbound("selected-engine"),
            resolveServerTag = "real-dns",
        )

        assertEquals(5, compiled.length())
        assertEquals("resolve", compiled.getJSONObject(0).getString("action"))
        assertEquals("selected-engine", compiled.getJSONObject(1).getString("outbound"))
        assertEquals("example.org", compiled.getJSONObject(1).getJSONArray("domain").getString(0))
        assertEquals("one.exe", compiled.getJSONObject(2).getJSONArray("process_name").getString(0))
        assertEquals("direct", compiled.getJSONObject(2).getString("outbound"))
        assertEquals("block", compiled.getJSONObject(3).getString("outbound"))
        assertEquals("block", compiled.getJSONObject(4).getString("outbound"))
        assertEquals("route", compiled.getJSONObject(4).getString("action"))
    }

    @Test
    fun `bridge resolution precedes user rules and keeps explicit selectors matchable`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.DIRECT,
            rules = listOf(
                rule(
                    id = "direct-first",
                    priority = 5,
                    processNames = listOf("first"),
                    action = DesktopRoutingAction.DIRECT,
                ),
                rule(
                    id = "warp-second",
                    priority = 10,
                    domains = listOf("example.org"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "WARP",
                ),
                rule(
                    id = "warp-process",
                    priority = 7,
                    processNames = listOf("browser.exe"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "WARP",
                ),
            ),
        )

        val compiled = DesktopRoutingPolicySingboxCompiler.compile(
            policy = policy,
            activeEngine = DesktopRoutingEngineOutbound("active-outbound"),
            engineOutbounds = mapOf("WARP" to DesktopRoutingEngineOutbound("warp-bridge", isBridge = true)),
            resolveServerTag = "real-upstream-dns",
        )

        assertEquals(5, compiled.length())
        assertEquals("resolve", compiled.getJSONObject(0).getString("action"))
        assertEquals("real-upstream-dns", compiled.getJSONObject(0).getString("server"))
        assertEquals("warp-bridge", compiled.getJSONObject(1).getString("outbound"))
        assertEquals("warp-bridge", compiled.getJSONObject(1).getJSONArray("preferred_by").getString(0))
        assertEquals("warp-bridge", compiled.getJSONObject(2).getString("outbound"))
        assertEquals("warp-bridge", compiled.getJSONObject(2).getJSONArray("preferred_by").getString(0))
        assertEquals("direct", compiled.getJSONObject(3).getString("outbound"))
        assertEquals("direct", compiled.getJSONObject(4).getString("outbound"))
    }

    @Test
    fun `bridge compilation requires a valid upstream resolver tag`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            rules = emptyList(),
        )
        val bridge = DesktopRoutingEngineOutbound("warp-bridge", isBridge = true)

        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(policy, bridge)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(policy, bridge, resolveServerTag = "invalid tag")
        }
    }

    @Test
    fun `unsupported engine mapping fails closed instead of becoming direct`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.DIRECT,
            rules = listOf(
                rule(
                    domains = listOf("unsupported.example"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "missing-engine",
                ),
            ),
        )

        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(
                policy = policy,
                activeEngine = DesktopRoutingEngineOutbound("active-vpn"),
            )
        }

        assertEquals("No sing-box outbound is mapped for the selected engine", failure.message)
    }

    @Test
    fun `compiler uses configured engine mappings and custom terminal action tags`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            defaultEngineId = "WARP",
            rules = listOf(
                rule(id = "direct", domains = listOf("direct.example"), action = DesktopRoutingAction.DIRECT),
                rule(id = "blocked", domains = listOf("blocked.example"), action = DesktopRoutingAction.BLOCK),
            ),
        )

        val compiled = DesktopRoutingPolicySingboxCompiler.compile(
            policy = policy,
            activeEngine = DesktopRoutingEngineOutbound("active-engine"),
            engineOutbounds = mapOf("WARP" to DesktopRoutingEngineOutbound("mapped-warp")),
            directOutboundTag = "host-direct",
            blockOutboundTag = "policy-block",
        )

        assertEquals("host-direct", compiled.getJSONObject(0).getString("outbound"))
        assertEquals("policy-block", compiled.getJSONObject(1).getString("outbound"))
        assertEquals("mapped-warp", compiled.getJSONObject(2).getString("outbound"))
    }

    @Test
    fun `compiler accepts exact Linux route rule limit and rejects first excess selector`() {
        fun anyRule(index: Int, selectorCount: Int) =
            rule(
                id = "many-$index",
                processNames = if (selectorCount >= 1) listOf("app-$index") else emptyList(),
                processPaths = if (selectorCount >= 2) listOf("/opt/app-$index") else emptyList(),
                domains = if (selectorCount >= 3) listOf("host-$index.example") else emptyList(),
                domainSuffixes = if (selectorCount >= 4) listOf("suffix-$index.example") else emptyList(),
                ipCidrs = if (selectorCount >= 5) listOf("192.0.${index / 256}.${index % 256}/32") else emptyList(),
                action = DesktopRoutingAction.DIRECT,
                matchMode = DesktopRoutingMatchMode.ANY,
            )

        val atLimit = DesktopRoutingPolicy(
            DesktopRoutingAction.BLOCK,
            List(204) { anyRule(it, 5) },
        )
        val validCompilation = DesktopRoutingPolicySingboxCompiler.compile(
            policy = atLimit,
            activeEngine = DesktopRoutingEngineOutbound("active-vpn"),
            resolveServerTag = "real-dns",
        )

        assertEquals(1_022, validCompilation.length())
        assertEquals("direct", validCompilation.getJSONObject(1_020).getString("outbound"))
        assertEquals("block", validCompilation.getJSONObject(1_021).getString("outbound"))
        assertEquals(setOf("action", "outbound"), validCompilation.getJSONObject(1_021).keys().asSequence().toSet())

        val overLimit = DesktopRoutingPolicy(
            DesktopRoutingAction.DIRECT,
            atLimit.rules + anyRule(204, 1),
        )

        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicySingboxCompiler.compile(
                policy = overLimit,
                activeEngine = DesktopRoutingEngineOutbound("active-vpn"),
                resolveServerTag = "real-dns",
            )
        }

        assertEquals("Routing groups expand beyond the Linux policy router rule limit", failure.message)
    }

    @Test
    fun `bridge default route excludes local interface destinations`() {
        val compiled = DesktopRoutingPolicySingboxCompiler.compile(
            policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            activeEngine = DesktopRoutingEngineOutbound("bridge-out", isBridge = true),
            resolveServerTag = "real-upstream-dns",
        )

        assertEquals("resolve", compiled.getJSONObject(0).getString("action"))
        assertEquals("bridge-out", compiled.getJSONObject(1).getString("outbound"))
        assertEquals("bridge-out", compiled.getJSONObject(1).getJSONArray("preferred_by").getString(0))
    }

    @Test
    fun `compiler adds sing-box suffix marker while model stores canonical suffix`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.DIRECT,
            rules = listOf(
                rule(domainSuffixes = listOf("example.org"), action = DesktopRoutingAction.ENGINE),
            ),
        )

        val compiled = DesktopRoutingPolicySingboxCompiler.compile(
            policy = policy,
            activeEngine = DesktopRoutingEngineOutbound("active-outbound"),
        )

        assertEquals("example.org", policy.rules.single().domainSuffixes.single())
        assertEquals(".example.org", compiled.getJSONObject(0).getJSONArray("domain_suffix").getString(0))
    }

    @Test
    fun `ANY groups expand selectors contiguously so first overlapping group wins and final stays last`() {
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.BLOCK,
            rules = listOf(
                rule(
                    id = "first",
                    priority = 10,
                    processNames = listOf("browser"),
                    domains = listOf("example.org"),
                    ipCidrs = listOf("2001:db8::/32"),
                    action = DesktopRoutingAction.DIRECT,
                    matchMode = DesktopRoutingMatchMode.ANY,
                ),
                rule(
                    id = "overlap",
                    priority = 5,
                    domains = listOf("example.org"),
                    action = DesktopRoutingAction.ENGINE,
                ),
            ),
        )

        val compiled = DesktopRoutingPolicySingboxCompiler.compile(
            policy = policy,
            activeEngine = DesktopRoutingEngineOutbound("vpn"),
            resolveServerTag = "real-dns",
        )

        assertEquals(6, compiled.length())
        assertEquals("resolve", compiled.getJSONObject(0).getString("action"))
        assertEquals("browser", compiled.getJSONObject(1).getJSONArray("process_name").getString(0))
        assertEquals("direct", compiled.getJSONObject(1).getString("outbound"))
        assertEquals("example.org", compiled.getJSONObject(2).getJSONArray("domain").getString(0))
        assertEquals("direct", compiled.getJSONObject(2).getString("outbound"))
        assertEquals("2001:db8::/32", compiled.getJSONObject(3).getJSONArray("ip_cidr").getString(0))
        assertEquals("direct", compiled.getJSONObject(3).getString("outbound"))
        assertEquals("vpn", compiled.getJSONObject(4).getString("outbound"))
        assertEquals("block", compiled.getJSONObject(5).getString("outbound"))
        assertEquals(setOf("action", "outbound"), compiled.getJSONObject(5).keys().asSequence().toSet())
    }

    @Test
    fun `version one policies migrate to ordered ALL groups and version two exports groups`() {
        val versionOne = """
            {"version":1,"defaultAction":"DIRECT","rules":[{"id":"legacy","priority":1,"enabled":true,"processNames":["curl"],"processPaths":[],"domains":[],"domainSuffixes":[],"ipCidrs":[],"action":"BLOCK"}]}
        """.trimIndent()

        val migrated = DesktopRoutingPolicyJson.fromJson(versionOne)

        assertEquals(DesktopRoutingMatchMode.ALL, migrated.rules.single().matchMode)
        val exported = JSONObject(DesktopRoutingPolicyJson.toJson(migrated))
        assertEquals(2, exported.getInt("version"))
        assertEquals("legacy", exported.getJSONArray("groups").getJSONObject(0).getString("id"))
        assertEquals("ALL", exported.getJSONArray("groups").getJSONObject(0).getString("matchMode"))
    }

    @Test
    fun `import canonicalizes international domains and IP prefixes`() {
        val source = DesktopRoutingPolicyJson.toJson(
            DesktopRoutingPolicy(
                defaultAction = DesktopRoutingAction.DIRECT,
                rules = listOf(
                    rule(
                        domains = listOf("xn--bcher-kva.example"),
                        ipCidrs = listOf("192.0.2.0/24"),
                        action = DesktopRoutingAction.ENGINE,
                    ),
                ),
            ),
        ).replace("xn--bcher-kva.example", "BÜCHER.example")

        val imported = DesktopRoutingPolicyJson.fromJson(source.replace("192.0.2.0/24", "192.0.2.7/24"))

        assertEquals("xn--bcher-kva.example", imported.rules.single().domains.single())
        assertEquals("192.0.2.0/24", imported.rules.single().ipCidrs.single())
    }

    private fun emptyPolicy() = DesktopRoutingPolicy(DesktopRoutingAction.DIRECT, emptyList())

    private fun rule(
        id: String = "rule",
        priority: Int = 0,
        enabled: Boolean = true,
        processNames: List<String> = listOf("app"),
        processPaths: List<String> = emptyList(),
        domains: List<String> = emptyList(),
        domainSuffixes: List<String> = emptyList(),
        ipCidrs: List<String> = emptyList(),
        action: DesktopRoutingAction,
        engineId: String? = null,
        matchMode: DesktopRoutingMatchMode = DesktopRoutingMatchMode.ALL,
    ) = DesktopRoutingRule(
        id = id,
        priority = priority,
        enabled = enabled,
        processNames = processNames,
        processPaths = processPaths,
        domains = domains,
        domainSuffixes = domainSuffixes,
        ipCidrs = ipCidrs,
        action = action,
        engineId = engineId,
        matchMode = matchMode,
    )
}
