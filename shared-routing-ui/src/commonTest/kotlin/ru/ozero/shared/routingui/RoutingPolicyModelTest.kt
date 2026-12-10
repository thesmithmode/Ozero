package ru.ozero.shared.routingui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun identifiersAcceptTheFullSupportedAlphabetAndRejectMalformedValues() {
        assertEquals(
            "A9._-z",
            RoutingPolicyRuleModel(id = "A9._-z", priority = 0, processNames = listOf("app")).id,
        )
        assertEquals(
            "x".repeat(128),
            RoutingPolicyRuleModel(id = "x".repeat(128), priority = 0, processNames = listOf("app")).id,
        )

        listOf("", "_leading", "-leading", " space", "has space", "x".repeat(129)).forEach { invalid ->
            assertFailsWith<IllegalArgumentException>(invalid) {
                RoutingPolicyRuleModel(id = invalid, priority = 0, processNames = listOf("app"))
            }
        }
        listOf("", "bad id", ".leading", "x".repeat(129)).forEach { invalid ->
            assertFailsWith<IllegalArgumentException>(invalid) {
                RoutingPolicyTarget(engineId = invalid)
            }
        }
    }

    @Test
    fun prioritiesAcceptBothBoundsAndRejectNegativeAndIntegerOverflow() {
        assertEquals(0, rule("zero", priority = 0).priority)
        assertEquals(RoutingPolicyModelLimits.MAX_RULE_PRIORITY, rule("max", priority = 100_000).priority)
        listOf(-1, 100_001, Int.MIN_VALUE, Int.MAX_VALUE).forEach { invalid ->
            assertFailsWith<IllegalArgumentException>(invalid.toString()) {
                rule("invalid-$invalid", priority = invalid)
            }
        }
        assertEquals(0, RoutingPolicyEditorEvents.parsePriority("0"))
        assertEquals(100_000, RoutingPolicyEditorEvents.parsePriority("100000"))
        listOf("-1", "100001", "2147483648", "", " 4", "4 ", "1.0").forEach { invalid ->
            assertNull(RoutingPolicyEditorEvents.parsePriority(invalid), invalid)
        }
    }

    @Test
    fun selectorListsEnforceCountLengthWhitespaceAndUniquenessLimits() {
        val maxValues = List(RoutingPolicyModelLimits.MAX_VALUES_PER_SELECTOR) { "app-$it" }
        assertTrue(RoutingPolicyEditorEvents.isValidSelectorValues(maxValues))
        assertTrue(
            RoutingPolicyEditorEvents.isValidSelectorValues(
                listOf("x".repeat(RoutingPolicyModelLimits.MAX_SELECTOR_VALUE_LENGTH)),
            ),
        )

        assertFailsWith<IllegalArgumentException> {
            rule("too-many", names = maxValues + "extra")
        }
        assertFailsWith<IllegalArgumentException> {
            rule("too-long", names = listOf("x".repeat(RoutingPolicyModelLimits.MAX_SELECTOR_VALUE_LENGTH + 1)))
        }
        listOf(" leading", "trailing ", "\t", "\n").forEachIndexed { index, invalid ->
            assertFailsWith<IllegalArgumentException>("selector-$index") {
                rule("invalid-selector-$index", names = listOf(invalid))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            rule("duplicate-after-input", names = listOf("app.exe", "app.exe"))
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyRuleModel(
                id = "too-many-paths",
                priority = 0,
                processPaths = List(RoutingPolicyModelLimits.MAX_VALUES_PER_SELECTOR + 1) { "path-$it" },
            )
        }
    }

    @Test
    fun eachSelectorTypeMakesARuleApplicable() {
        val selectors = listOf(
            RoutingPolicyRuleModel(id = "name", priority = 0, processNames = listOf("app.exe")),
            RoutingPolicyRuleModel(id = "path", priority = 0, processPaths = listOf("/usr/bin/app")),
            RoutingPolicyRuleModel(id = "domain", priority = 0, domains = listOf("example.org")),
            RoutingPolicyRuleModel(id = "suffix", priority = 0, domainSuffixes = listOf("example.org")),
            RoutingPolicyRuleModel(id = "ip", priority = 0, ipCidrs = listOf("192.0.2.1")),
        )

        selectors.forEach { rule ->
            assertTrue(rule.hasSelectors(), rule.id)
            assertEquals(rule, RoutingPolicyModel(rules = listOf(rule)).rules.single())
        }
    }

    @Test
    fun policyAcceptsMaximumRuleCountAndRejectsExcess() {
        val rules = List(RoutingPolicyModelLimits.MAX_RULES) { index ->
            rule("rule-$index", priority = index, names = listOf("app-$index"))
        }
        assertEquals(RoutingPolicyModelLimits.MAX_RULES, RoutingPolicyModel(rules = rules).rules.size)
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyModel(rules = rules + rule("too-many", names = listOf("extra")))
        }
    }

    @Test
    fun selectorNormalizationTrimsLinesThenAppliesValueNormalizationAndDeduplicates() {
        assertEquals(
            listOf("A.EXE", "B.EXE"),
            RoutingPolicyEditorEvents.normalizeSelectorLines("\r\n a.exe \r\na.exe\n b.exe \n") { it.uppercase() },
        )
        assertEquals(emptyList(), RoutingPolicyEditorEvents.normalizeSelectorLines("\n  \n\r\n"))
        assertEquals("example.org", RoutingPolicyEditorEvents.normalizeDomainSelector(" .EXAMPLE.ORG. ", suffix = true))
        assertEquals(".example.org", RoutingPolicyEditorEvents.normalizeDomainSelector(" .EXAMPLE.ORG. "))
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
    fun addRuleSaturatesPriorityWithoutOverflowAndRejectsDuplicateIdentifiers() {
        val maxed = RoutingPolicyModel(rules = listOf(rule("maxed", priority = 100_000)))

        val added = RoutingPolicyEditorEvents.addRule(maxed, "another")

        assertEquals(100_000, added.rules.last().priority)
        assertEquals(100_000, maxed.rules.single().priority)
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyEditorEvents.addRule(maxed, "maxed")
        }
        assertEquals(1, RoutingPolicyEditorEvents.addRule(RoutingPolicyModel(), "first").rules.single().priority)
    }

    @Test
    fun updateRequiresExistingRuleAndAtLeastOneSelector() {
        val policy = RoutingPolicyModel(rules = listOf(rule("existing", names = listOf("app.exe"))))

        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyEditorEvents.updateRule(policy, rule("missing", names = listOf("other.exe")))
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingPolicyEditorEvents.updateRule(
                policy,
                RoutingPolicyRuleModel(id = "existing", priority = 1),
            )
        }
        val updated = RoutingPolicyEditorEvents.updateRule(
            policy,
            policy.rules.single().copy(enabled = false, action = RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK)),
        )
        assertEquals(false, updated.rules.single().enabled)
        assertEquals(RoutingPolicyActionKind.BLOCK, updated.rules.single().action.kind)
    }

    @Test
    fun removingUnknownRuleIsIdempotent() {
        val policy = RoutingPolicyModel(rules = listOf(rule("existing", names = listOf("app.exe"))))

        assertEquals(policy, RoutingPolicyEditorEvents.removeRule(policy, "missing"))
        assertEquals(emptyList(), RoutingPolicyEditorEvents.removeRule(policy, "existing").rules)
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
