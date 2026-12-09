package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopRoutingRuleValidationTest {
    @Test
    fun `rule accepts inclusive priority and selector count limits`() {
        val selectors = DesktopRoutingPolicyJson.MAX_VALUES_PER_SELECTOR
        rule(
            id = "r",
            priority = DesktopRoutingPolicyJson.MAX_RULE_PRIORITY,
            processNames = List(selectors) { "app-$it" },
            processPaths = List(selectors) { "/opt/app-$it" },
            domains = List(selectors) { "domain-$it.example" },
            domainSuffixes = List(selectors) { "suffix-$it.example" },
            ipCidrs = List(selectors) { "192.0.${it / 256}.${it % 256}/32" },
        )
    }

    @Test
    fun `rule rejects invalid ids priorities selectors and engine mappings`() {
        val invalidRules = listOf(
            { rule(id = "invalid id") },
            { rule(priority = -1) },
            { rule(priority = DesktopRoutingPolicyJson.MAX_RULE_PRIORITY + 1) },
            {
                rule(
                    processNames = List(DesktopRoutingPolicyJson.MAX_VALUES_PER_SELECTOR + 1) { "app-$it" },
                )
            },
            { rule(processNames = listOf("folder/app")) },
            { rule(processPaths = listOf("relative/app")) },
            { rule(processPaths = listOf("/opt/app", "/opt/app")) },
            { rule(domains = listOf("EXAMPLE.org")) },
            { rule(domains = listOf("example.org", "example.org")) },
            { rule(domainSuffixes = listOf(".example.org")) },
            { rule(domainSuffixes = listOf("example.org", "example.org")) },
            { rule(ipCidrs = listOf("192.0.2.7/24")) },
            { rule(ipCidrs = listOf("192.0.2.0/24", "192.0.2.0/24")) },
            {
                rule(
                    processNames = emptyList(),
                    action = DesktopRoutingAction.DIRECT,
                )
            },
            {
                rule(
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "invalid engine",
                )
            },
            {
                rule(
                    action = DesktopRoutingAction.DIRECT,
                    engineId = "WARP",
                )
            },
        )

        invalidRules.forEach { create ->
            assertThrows(IllegalArgumentException::class.java) { create() }
        }
    }

    @Test
    fun `policy rejects duplicate rules invalid defaults and excess entries`() {
        val duplicate = rule(id = "duplicate")
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicy(DesktopRoutingAction.DIRECT, listOf(duplicate, duplicate))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList(), defaultEngineId = "invalid engine")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicy(DesktopRoutingAction.DIRECT, emptyList(), defaultEngineId = "WARP")
        }

        val tooManyRules = List(DesktopRoutingPolicyJson.MAX_ROUTING_RULES + 1) { index ->
            rule(id = "rule-$index")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicy(DesktopRoutingAction.DIRECT, tooManyRules)
        }
    }

    private fun rule(
        id: String = "rule",
        priority: Int = 0,
        processNames: List<String> = listOf("app"),
        processPaths: List<String> = emptyList(),
        domains: List<String> = emptyList(),
        domainSuffixes: List<String> = emptyList(),
        ipCidrs: List<String> = emptyList(),
        action: DesktopRoutingAction = DesktopRoutingAction.DIRECT,
        engineId: String? = null,
    ) = DesktopRoutingRule(
        id = id,
        priority = priority,
        enabled = true,
        processNames = processNames,
        processPaths = processPaths,
        domains = domains,
        domainSuffixes = domainSuffixes,
        ipCidrs = ipCidrs,
        action = action,
        engineId = engineId,
    )
}
