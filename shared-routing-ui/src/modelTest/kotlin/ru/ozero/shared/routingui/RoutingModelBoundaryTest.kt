package ru.ozero.shared.routingui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutingModelBoundaryTest {
    @Test
    fun eachSourceKindCountsOnceAndRejectsInvalidText() {
        val sources = listOf(
            RoutingGroupSources(ruleSets = listOf("geosite:google")),
            RoutingGroupSources(
                remoteRuleSets = listOf(RemoteRuleSet("a", "https://example.org/a", RuleSetKind.DOMAIN)),
            ),
            RoutingGroupSources(domains = listOf("example.org")),
            RoutingGroupSources(domainSuffixes = listOf("example.org")),
            RoutingGroupSources(domainKeywords = listOf("example")),
            RoutingGroupSources(domainRegexes = listOf("^example")),
            RoutingGroupSources(ipCidrs = listOf("192.0.2.0/24")),
            RoutingGroupSources(ports = listOf(443)),
            RoutingGroupSources(portRanges = listOf("1:2")),
            RoutingGroupSources(networks = listOf(RoutingNetwork.TCP)),
            RoutingGroupSources(protocols = listOf("tls")),
            RoutingGroupSources(processNames = listOf("app")),
            RoutingGroupSources(processPaths = listOf("/bin/app")),
            RoutingGroupSources(userIds = listOf(0)),
        )
        sources.forEach {
            assertEquals(1, it.matcherCount())
            assertFalse(it.isEmpty())
        }
        val invalidText = listOf("", " ", " padded", "padded ", "x".repeat(RoutingModelRules.MAX_VALUE_LENGTH + 1))
        invalidText.forEach {
            assertFailsWith<IllegalArgumentException> { RoutingGroupSources(domainKeywords = listOf(it)) }
            assertFailsWith<IllegalArgumentException> { RoutingGroupSources(domainRegexes = listOf(it)) }
            assertFailsWith<IllegalArgumentException> { RoutingGroupSources(processPaths = listOf(it)) }
        }
        assertEquals(1, RoutingGroupSources(ports = listOf(443), portRanges = listOf("1:2")).matcherCount())
        assertEquals(1, sources[0].copy(remoteRuleSets = sources[1].remoteRuleSets).matcherCount())
    }

    @Test
    fun numericAndUrlValidationCoversBoundsAndMalformedInputs() {
        listOf("1:1", "1:65535", ":65535", "65535:").forEach {
            assertTrue(RoutingModelRules.isPortRange(it), it)
        }
        listOf("", ":", "0:", ":0", "0:1", "1:0", "65536:", ":65536", "2:1", "-1:2", "1:2:3", "123456:").forEach {
            assertFalse(RoutingModelRules.isPortRange(it), it)
        }
        RoutingGroupSources(ports = listOf(1, 65535), userIds = listOf(0, Int.MAX_VALUE))
        listOf(listOf(-1), listOf(65536), listOf(1, 1)).forEach {
            assertFailsWith<IllegalArgumentException> { RoutingGroupSources(ports = it) }
        }
        assertTrue(RoutingModelRules.isHttpsUrl("https://example.org:443/a"))
        listOf("http://example.org", "https://", "https://user@example.org", "https://example.org/a b").forEach {
            assertFalse(RoutingModelRules.isHttpsUrl(it), it)
        }
        val oversizedUrl = "https://example.org/" + "x".repeat(RoutingModelRules.MAX_VALUE_LENGTH)
        assertFalse(RoutingModelRules.isHttpsUrl(oversizedUrl))
        assertTrue(RoutingModelRules.isIdentifier("A9._-z"))
        listOf("", "_a", "-a", "a b", "a".repeat(129)).forEach { assertFalse(RoutingModelRules.isIdentifier(it)) }
    }

    @Test
    fun actionsAndDnsModesRemainExplicit() {
        val source = RoutingGroupSources(domains = listOf("example.org"))
        val actions = listOf(
            RoutingGroupAction.Auto,
            RoutingGroupAction.Direct,
            RoutingGroupAction.Block,
            RoutingGroupAction.engine("warp"),
        )
        actions.forEach { action ->
            val group = RoutingGroup("g", "Group", true, action, source)
            val expectedDns = if (action == RoutingGroupAction.Direct) RoutingDnsMode.DIRECT else RoutingDnsMode.TUNNEL
            assertEquals(expectedDns, group.effectiveDnsMode)
            assertEquals(RoutingDnsMode.DIRECT, group.copy(dnsMode = RoutingDnsMode.DIRECT).effectiveDnsMode)
            assertEquals(RoutingDnsMode.TUNNEL, group.copy(dnsMode = RoutingDnsMode.TUNNEL).effectiveDnsMode)
        }
        assertFailsWith<IllegalArgumentException> { RoutingGroupAction(RoutingGroupActionKind.ENGINE, "") }
        assertFailsWith<IllegalArgumentException> { RoutingGroupAction(RoutingGroupActionKind.DIRECT, "warp") }
        assertNull(RoutingGroupAction.Auto.engineId)
        assertEquals(5, DnsProvider.entries.size)
        DnsProvider.entries.filter { it != DnsProvider.ENGINE }.forEach {
            assertTrue(it.endpoint!!.startsWith("https://"))
            assertTrue(it.bootstrapAddress!!.isNotBlank())
            assertTrue(it.tlsName!!.isNotBlank())
        }
        assertNull(DnsProvider.ENGINE.endpoint)
    }

    @Test
    fun operationsHandleMissingIdsAndGapsWithoutMutatingInput() {
        val first = RoutingGroup("group-1", "First", false, RoutingGroupAction.Auto)
        val third = first.copy(id = "group-3")
        val config = RoutingConfig(groups = listOf(first, third))
        val (added, next) = RoutingGroupOps.addGroup(config)
        assertEquals("group-2", next.id)
        assertEquals(listOf(first, third), config.groups)
        assertEquals(listOf(first, third, next), added.groups)
        assertEquals(config, RoutingGroupOps.remove(config, "missing"))
        assertEquals(config, RoutingGroupOps.setEnabled(config, "missing", false))
        assertEquals(config, RoutingGroupOps.setEnabled(config, first.id, true))
        assertEquals(config, RoutingGroupOps.move(config, "missing", -1))
        assertEquals(listOf(third, first), RoutingGroupOps.move(config, first.id, 1).groups)
        assertNull(RoutingGroupOps.parsePorts("2147483648"))
        assertNull(RoutingGroupOps.parsePorts("-1"))
        assertEquals(listOf("one", "two"), RoutingGroupOps.lines(" one\n two\none\n "))
    }
}
