package ru.ozero.shared.routingui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RoutingPolicyModelTest {
    @Test
    fun policyCopyPreservesPrioritySelectorsAndTargets() {
        val rule = RoutingPolicyRuleModel(
            id = "browser",
            priority = 25,
            processNames = listOf("browser.exe"),
            processPaths = listOf("C:\\Apps\\Browser\\browser.exe"),
            domains = listOf("example.org"),
            domainSuffixes = listOf("media.example.org"),
            ipCidrs = listOf("203.0.113.0/24"),
            action = RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "warp"),
        )
        val policy = RoutingPolicyModel(
            defaultAction = RoutingPolicyTarget(RoutingPolicyActionKind.DIRECT),
            rules = listOf(rule),
        )

        val restored = policy.copy(
            defaultAction = policy.defaultAction.copy(),
            rules = policy.rules.map { it.copy(action = it.action.copy()) },
        )

        assertEquals(policy, restored)
    }

    @Test
    fun modelRejectsDuplicateIdsSelectorsAndSelectorlessRules() {
        val first = rule("same-id", names = listOf("browser.exe"))
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyModel(rules = listOf(first, first.copy(priority = 9)))
        }
        assertFailsWith<IllegalArgumentException> {
            rule("duplicate-selector", names = listOf("browser.exe", "browser.exe"))
        }
        assertFailsWith<IllegalArgumentException> {
            rule("blank-selector", names = listOf(""))
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyModel(rules = listOf(RoutingPolicyRuleModel(id = "empty", priority = 0)))
        }
    }

    @Test
    fun modelRejectsOutOfRangePriorityAndIncompatibleEngineTarget() {
        assertFailsWith<IllegalArgumentException> {
            rule("too-high", priority = RoutingPolicyModelLimits.MAX_RULE_PRIORITY + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK, "warp")
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "invalid id")
        }
    }

    @Test
    fun editorNormalizesSelectorLinesAndPriorityInput() {
        assertEquals(
            listOf("browser.exe", "player.exe"),
            RoutingPolicyEditorEvents.normalizeSelectorLines(" browser.exe \n\nplayer.exe\nbrowser.exe "),
        )
        assertEquals(
            listOf("example.org", "media.example.org"),
            RoutingPolicyEditorEvents.normalizeSelectorLines("EXAMPLE.ORG.\nexample.org\nMedia.Example.Org") {
                RoutingPolicyEditorEvents.normalizeDomainSelector(it)
            },
        )
        assertEquals(
            listOf("example.org"),
            RoutingPolicyEditorEvents.normalizeSelectorLines(".Example.Org.") {
                RoutingPolicyEditorEvents.normalizeDomainSelector(it, suffix = true)
            },
        )
        assertEquals(20, RoutingPolicyEditorEvents.parsePriority("20"))
        assertNull(RoutingPolicyEditorEvents.parsePriority("100001"))
        assertNull(RoutingPolicyEditorEvents.parsePriority("priority"))
    }

    @Test
    fun editorAddUpdateRemoveEventsKeepRulesValidAndOrdered() {
        val first = rule("first", priority = 7, names = listOf("first.exe"))
        val second = rule("second", priority = 2, names = listOf("second.exe"))
        val initial = RoutingPolicyModel(rules = listOf(first, second))

        val added = RoutingPolicyEditorEvents.addRule(initial, "draft")
        assertEquals(listOf("first", "second", "draft"), added.rules.map { it.id })
        assertEquals(8, added.rules.last().priority)
        assertEquals(false, added.rules.last().enabled)
        assertEquals(listOf("ozero-new-rule.exe"), added.rules.last().processNames)

        val updated = RoutingPolicyEditorEvents.updateRule(
            added,
            added.rules.last().copy(action = RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK)),
        )
        assertEquals(RoutingPolicyActionKind.BLOCK, updated.rules.last().action.kind)
        assertEquals(listOf("first", "second", "draft"), updated.rules.map { it.id })

        val removed = RoutingPolicyEditorEvents.removeRule(updated, "second")
        assertEquals(listOf("first", "draft"), removed.rules.map { it.id })
    }

    @Test
    fun editorDisplaysRulesByDescendingPriorityAndKeepsEqualPriorityOrderStable() {
        val firstEqual = rule("equal-first", priority = 5, names = listOf("first.exe"))
        val high = rule("high", priority = 10, names = listOf("high.exe"))
        val secondEqual = rule("equal-second", priority = 5, names = listOf("second.exe"))
        val low = rule("low", priority = 0, names = listOf("low.exe"))
        val policy = RoutingPolicyModel(rules = listOf(firstEqual, high, secondEqual, low))

        assertEquals(
            listOf("high", "equal-first", "equal-second", "low"),
            RoutingPolicyEditorEvents.rulesForDisplay(policy).map { it.id },
        )
        assertEquals(listOf("equal-first", "high", "equal-second", "low"), policy.rules.map { it.id })

        val added = RoutingPolicyEditorEvents.addRule(policy, "new")
        assertEquals("new", RoutingPolicyEditorEvents.rulesForDisplay(added).first().id)
    }

    private fun rule(
        id: String,
        priority: Int = 0,
        names: List<String> = listOf("sample.exe"),
    ) = RoutingPolicyRuleModel(id = id, priority = priority, processNames = names)
}
