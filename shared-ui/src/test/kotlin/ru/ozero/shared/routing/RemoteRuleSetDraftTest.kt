package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import ru.ozero.shared.routingui.RoutingModelRules

class RemoteRuleSetDraftTest {
    private val first = RemoteRuleSet("first", "https://example.org/first.srs", RuleSetKind.DOMAIN)
    private val second = RemoteRuleSet("second", "https://example.org/second.srs", RuleSetKind.IP)
    private val group = RoutingGroup(
        "group", "Group", true, RoutingGroupAction.Block,
        RoutingGroupSources(
            remoteRuleSets = listOf(first, second),
            ports = listOf(443),
            portRanges = listOf("1000:2000"),
        ),
        matchAll = true,
    )

    @Test
    fun `remote validation errors use the selected language`() {
        val draft = RoutingGroupDraft(group)
        val full = draft.copy(remoteRuleSets = List(RoutingModelRules.MAX_VALUES) { first.copy(id = "id$it") })
        for (language in listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")) {
            val cases = listOf<Pair<String, () -> Unit>>(
                "remote_error_id" to { draft.saveRemoteRuleSet(null, "?", first.url, RuleSetKind.DOMAIN, language) },
                "remote_error_url" to {
                    draft.saveRemoteRuleSet(null, "new", "http://example.org", RuleSetKind.DOMAIN, language)
                },
                "remote_error_missing" to {
                    draft.saveRemoteRuleSet("missing", "new", first.url, RuleSetKind.DOMAIN, language)
                },
                "remote_error_duplicate" to {
                    draft.saveRemoteRuleSet(null, first.id, first.url, RuleSetKind.DOMAIN, language)
                },
                "remote_error_limit" to {
                    full.saveRemoteRuleSet(null, "new", first.url, RuleSetKind.DOMAIN, language)
                },
            )
            for ((key, operation) in cases) {
                val failure = assertThrows(RoutingDraftFailure::class.java) { operation() }
                assertEquals(routingEditorText(key, language), failure.message, "$key $language")
            }
        }
    }

    @Test
    fun `edit preserves order selection and match mode without mutating original`() {
        val draft = RoutingGroupDraft(group).toggleRemoteRuleSet(second.id)
        val edited = draft.saveRemoteRuleSet(first.id, "renamed", "https://example.org/new.srs", RuleSetKind.IP)
            .saveRemoteRuleSet(second.id, "second-new", second.url, RuleSetKind.DOMAIN)
        assertEquals(listOf("renamed", "second-new"), edited.remoteRuleSets.map { it.id })
        assertEquals(setOf("renamed"), edited.remoteRuleSetIds)
        val result = edited.copy(matchAll = false).toGroup()
        assertFalse(result.matchAll)
        assertEquals(listOf("renamed"), result.sources.remoteRuleSets.map { it.id })
        assertEquals(group.sources.ports, result.sources.ports)
        assertEquals(group.sources.portRanges, result.sources.portRanges)
        assertTrue(RoutingGroupDraft(group).matchAll)
        assertEquals(listOf(first, second), group.sources.remoteRuleSets)
    }

    @Test
    fun `add remove and select lists and round trip both match modes`() {
        val draft = RoutingGroupDraft(group).removeRemoteRuleSet(first.id)
            .saveRemoteRuleSet(null, " third ", " https://example.org/third.srs ", RuleSetKind.DOMAIN)
        assertEquals(listOf("second", "third"), draft.toGroup().sources.remoteRuleSets.map { it.id })
        assertEquals(draft, draft.toggleRemoteRuleSet("unknown"))
        for (matchAll in listOf(false, true)) {
            val config = RoutingConfig(groups = listOf(draft.copy(matchAll = matchAll).toGroup()))
            val restored = RoutingConfigCodec.fromJson(RoutingConfigCodec.toJson(config))
            assertEquals(config, restored)
            assertEquals(matchAll, RoutingGroupDraft(restored.groups.single()).matchAll)
        }
    }

    @Test
    fun `invalid and duplicate definitions cannot be applied`() {
        val draft = RoutingGroupDraft(group)
        val invalidUrls = listOf(
            "http://example.org/rules.srs", "file:///rules.srs", "https://user:pass@example.org/rules.srs",
            "https://example.org/rules.srs#fragment",
            "https://example.org:99999/rules.srs",
            "https://bad host/rules.srs",
        )
        for (url in invalidUrls) {
            assertThrows(RoutingDraftFailure::class.java) {
                draft.saveRemoteRuleSet(null, "valid", url, RuleSetKind.DOMAIN)
            }
        }
        for (id in listOf("", "-bad", "two words", "x".repeat(129), first.id)) {
            assertThrows(RoutingDraftFailure::class.java) {
                draft.saveRemoteRuleSet(null, id, first.url, RuleSetKind.DOMAIN)
            }
        }
        assertThrows(RoutingDraftFailure::class.java) {
            draft.saveRemoteRuleSet("missing", "new", first.url, RuleSetKind.DOMAIN)
        }
        assertEquals(listOf(first, second), draft.remoteRuleSets)
    }

    @Test
    fun `both platforms compile selected lists and port ranges as separate condition types`() {
        val files = object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry): String? = null
            override fun remotePath(remote: RemoteRuleSet): String = "/rules/${remote.id}.srs"
        }
        for (android in listOf(false, true)) {
            for (matchAll in listOf(false, true)) {
                val edited = RoutingGroupDraft(group).copy(matchAll = matchAll).toGroup()
                val compiled = RoutingConfigSingboxCompiler.compile(
                    RoutingConfig(groups = listOf(edited), privateDirect = false),
                    RoutingEngineOutbound("engine"),
                    files = files,
                    fakeipServerTag = "fake",
                    directDnsServerTag = "direct-dns",
                    resolveServerTag = "resolve",
                    android = android,
                )
                val rules = (0 until compiled.routeRules.length()).map(compiled.routeRules::getJSONObject)
                    .filter { it.optString("outbound") == "block" }
                if (matchAll) {
                    val logical = rules.single()
                    assertEquals("and", logical.getString("mode"))
                    val selectors = logical.getJSONArray("rules")
                    assertEquals(2, selectors.length())
                    assertTrue(selectors.getJSONObject(0).has("rule_set"))
                    assertTrue(selectors.getJSONObject(1).has("port"))
                    assertTrue(selectors.getJSONObject(1).has("port_range"))
                } else {
                    assertEquals(3, rules.size)
                    assertTrue(rules.any { it.has("rule_set") })
                    assertTrue(rules.any { it.has("port") })
                    assertTrue(rules.any { it.has("port_range") })
                }
            }
        }
    }
}
