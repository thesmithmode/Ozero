package ru.ozero.shared.routingui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutingSelectorBoundaryTest {
    @Test
    fun equivalentPortSpellingsProduceValidSources() {
        val ports = requireNotNull(RoutingGroupOps.parsePorts("1 443,0443\n65535 01"))
        assertEquals(listOf(1, 443, 65535), RoutingGroupSources(ports = ports).ports)
        assertNull(RoutingGroupOps.parsePorts("1,0"))
        listOf(listOf(0), listOf(65536), listOf(1, 1)).forEach {
            assertFailsWith<IllegalArgumentException> { RoutingGroupSources(ports = it) }
        }
    }

    @Test
    fun sourceLimitsAreInclusiveForDistinctEntries() {
        val ids = (1..RoutingModelRules.MAX_VALUES).toList()
        val sets = ids.map { RemoteRuleSet("set-$it", "https://example.org/$it", RuleSetKind.DOMAIN) }
        val sources = RoutingGroupSources(
            ports = ids,
            userIds = ids,
            remoteRuleSets = sets,
            domains = ids.map { "d$it.org" },
        )
        assertFailsWith<IllegalArgumentException> { sources.copy(userIds = ids + 0) }
        assertFailsWith<IllegalArgumentException> { sources.copy(ports = ids + 65535) }
        assertFailsWith<IllegalArgumentException> {
            sources.copy(remoteRuleSets = sets + sets.first().copy(id = "extra"))
        }
        assertFailsWith<IllegalArgumentException> { sources.copy(domains = sources.domains + "extra.org") }
    }

    @Test
    fun rejectUntrimmedAndOversizedNamesValuesAndUrls() {
        val name = "a".repeat(RoutingModelRules.MAX_NAME_LENGTH)
        val group = RoutingGroup("test", name, false, RoutingGroupAction.Direct)
        assertFailsWith<IllegalArgumentException> { group.copy(name = name + "a") }
        val value = "a".repeat(RoutingModelRules.MAX_VALUE_LENGTH)
        RoutingGroupSources(processNames = listOf(value))
        listOf(" ", " a", "a ", value + "a").forEach {
            assertFailsWith<IllegalArgumentException> { RoutingGroupSources(processNames = listOf(it)) }
        }
        assertFalse(RoutingModelRules.isHttpsUrl("https://example.org/$value"))
    }

    @Test
    fun migrationOnlyStripsTheStandalonePlaceholder() {
        val base = RoutingPolicyRuleModel("legacy", 1, processNames = listOf(RoutingMigration.N21_PLACEHOLDER))
        fun migrate(rule: RoutingPolicyRuleModel) =
            RoutingMigration.fromV2(RoutingPolicyModel(rules = listOf(rule))).groups.single()
        assertFalse(migrate(base).enabled)
        listOf(
            base.copy(processPaths = listOf("/bin/client")),
            base.copy(domains = listOf("example.org")),
            base.copy(domainSuffixes = listOf("example.org")),
            base.copy(ipCidrs = listOf("192.0.2.0/24")),
        ).forEach {
            val result = migrate(it)
            assertTrue(result.enabled)
            assertEquals(base.processNames, result.sources.processNames)
        }
    }
}
