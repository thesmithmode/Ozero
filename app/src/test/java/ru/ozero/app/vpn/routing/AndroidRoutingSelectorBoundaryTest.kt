package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingDraftFailure
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidRoutingSelectorBoundaryTest {
    private val group = RoutingGroup("group", "Group", false, RoutingGroupAction.Auto)

    @Test
    fun `process selectors reject malformed names and nonabsolute paths`() {
        val valid = RoutingGroupSources(
            processNames = listOf("org.example.app", "app.exe"),
            processPaths = listOf("/usr/bin/app", "C:\\Apps\\app.exe", "\\\\server\\share\\app.exe"),
        )
        RoutingConfigCodec.validateGroup(group.copy(sources = valid))
        val invalidSources = listOf(
            RoutingGroupSources(processNames = listOf("dir/app.exe")),
            RoutingGroupSources(processPaths = listOf("relative/app")),
            RoutingGroupSources(processPaths = listOf("/usr/bin/\u0001app")),
        )
        invalidSources.forEach { sources ->
            assertFailsWith<IllegalArgumentException>(sources.toString()) {
                RoutingConfigCodec.validateGroup(group.copy(sources = sources))
            }
        }
    }

    @Test
    fun `stored domains and networks must already be canonical`() {
        val invalidSources = listOf(
            RoutingGroupSources(domains = listOf("example.org.")),
            RoutingGroupSources(ipCidrs = listOf("192.0.2.1")),
            RoutingGroupSources(ipCidrs = listOf("x".repeat(129))),
        )
        invalidSources.forEach { sources ->
            assertFailsWith<IllegalArgumentException>(sources.toString()) {
                RoutingConfigCodec.validateGroup(group.copy(sources = sources))
            }
        }
        RoutingConfigCodec.validateGroup(
            group.copy(
                sources = RoutingGroupSources(domains = listOf("example.org"), ipCidrs = listOf("192.0.2.0/24")),
            ),
        )
    }

    @Test
    fun `editing a removed remote list fails and unselected edits remain unselected`() {
        val remote = RemoteRuleSet("old", "https://example.org/rules.srs", RuleSetKind.DOMAIN)
        val draft = RoutingGroupDraft(group).copy(remoteRuleSets = listOf(remote), remoteRuleSetIds = emptySet())
        assertFailsWith<RoutingDraftFailure> {
            draft.saveRemoteRuleSet("missing", "new", remote.url, RuleSetKind.DOMAIN)
        }
        val edited = draft.saveRemoteRuleSet("old", "new", remote.url, RuleSetKind.DOMAIN)
        assertEquals(listOf(remote.copy(id = "new")), edited.remoteRuleSets)
        assertTrue(edited.remoteRuleSetIds.isEmpty())
    }

    @Test
    fun `remote rule set URLs reject credentials fragments and invalid ports`() {
        val draft = RoutingGroupDraft(group)
        listOf(
            "https://user:pass@example.org/rules.srs",
            "https://example.org/rules.srs#fragment",
            "https://example.org:0/rules.srs",
            "https://example.org:65536/rules.srs",
            "https://./rules.srs",
            "https://example.org/%zz",
        ).forEach { url ->
            assertFailsWith<RoutingDraftFailure>(url) {
                draft.saveRemoteRuleSet(null, "remote", url, RuleSetKind.DOMAIN)
            }
        }
        val saved = draft.saveRemoteRuleSet(null, "remote", "https://example.org:443/rules.srs", RuleSetKind.DOMAIN)
        assertEquals(setOf("remote"), saved.remoteRuleSetIds)
    }
}
