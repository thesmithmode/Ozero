package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingAddresses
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
    fun `validation checks the current contents of a previously accepted selector list`() {
        // A read-only List can still be backed by a mutable list held by an importer.
        val names = mutableListOf("app.exe")
        val paths = mutableListOf("/usr/bin/app")
        val domains = mutableListOf("example.org")
        val networks = mutableListOf("192.0.2.0/24")
        val candidate = group.copy(
            sources = RoutingGroupSources(
                processNames = names,
                processPaths = paths,
                domains = domains,
                ipCidrs = networks,
            ),
        )
        RoutingConfigCodec.validateGroup(candidate)
        fun rejectChange(source: MutableList<String>, replacement: String) {
            val original = source.set(0, replacement)
            assertFailsWith<IllegalArgumentException> { RoutingConfigCodec.validateGroup(candidate) }
            source[0] = original
        }
        rejectChange(names, "app.exe ")
        rejectChange(names, "a".repeat(2049))
        rejectChange(paths, " /usr/bin/app")
        rejectChange(paths, "/" + "a".repeat(2048))
        rejectChange(domains, " example.org")
        rejectChange(networks, "192.0.2.0/24 ")
        RoutingConfigCodec.validateGroup(candidate)
    }

    @Test
    fun `literal selectors reject empty octets and compress the first longest IPv6 zero run`() {
        assertFailsWith<IllegalArgumentException> { RoutingAddresses.ip("192..2.1") }
        assertEquals("2001::1:0:0:2:3", RoutingAddresses.ip("2001:0:0:1:0:0:2:3").literal)
    }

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
        val updated = draft.saveRemoteRuleSet("old", "old", "https://example.org/next.srs", RuleSetKind.DOMAIN)
        assertEquals(listOf(remote.copy(url = "https://example.org/next.srs")), updated.remoteRuleSets)
        assertTrue(updated.remoteRuleSetIds.isEmpty())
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
