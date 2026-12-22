package ru.ozero.shared.routingui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class RoutingPolicyEditorTransitionTest {
    @Test
    fun ruleTargetChangesLeaveTheDefaultUntouchedAndDeduplicateEngineChoices() = runComposeUiTest {
        val rule = RoutingPolicyRuleModel(
            id = "primary",
            priority = 1,
            domains = listOf("example.org"),
            action = RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK),
        )
        val fallback = RoutingPolicyTarget(RoutingPolicyActionKind.DIRECT)
        val policy = mutableStateOf(RoutingPolicyModel(fallback, listOf(rule)))
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = listOf(
                        RoutingEngineOption(null, "Duplicate active"),
                        RoutingEngineOption("warp", "WARP"),
                        RoutingEngineOption("warp", "Duplicate WARP"),
                    ),
                    onPolicyChange = { policy.value = it },
                    onImportJson = {},
                    onExport = {},
                )
            }
        }

        val inRule = hasAnyAncestor(hasTestTag(RoutingPolicyEditorTags.RULE_PREFIX + rule.id))
        onNode(inRule and hasText("Engine")).performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Engine: Active engine").performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Duplicate active").assertDoesNotExist()
        onNodeWithText("Duplicate WARP").assertDoesNotExist()
        onNodeWithText("WARP").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "warp"), policy.value.rules.single().action)
        onNodeWithText("Engine: WARP").performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Active engine").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(RoutingPolicyTarget(), policy.value.rules.single().action)
        onNode(inRule and hasText("Direct")).performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(rule.copy(action = fallback), policy.value.rules.single())
        onNodeWithText("Engine: Active engine").assertDoesNotExist()
        onNode(inRule and hasText("Block")).performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(RoutingPolicyModel(fallback, listOf(rule)), policy.value)
    }

    @Test
    fun eachSelectorRejectsRemovingItsLastValueButAcceptsRemovalAfterAddingAnotherKind() = runComposeUiTest {
        val fields = listOf(
            "Process names, one per line" to "browser.exe",
            "Process paths, one per line" to "/opt/browser",
            "Exact domains, one per line" to "www.example.org",
            "Domain suffixes, one per line" to "example.org",
            "IP addresses or CIDRs, one per line" to "192.0.2.0/24",
        )
        val rule = RoutingPolicyRuleModel(id = "primary", priority = 1)
        val variants = listOf(
            rule.copy(processNames = listOf(fields[0].second)),
            rule.copy(processPaths = listOf(fields[1].second)),
            rule.copy(domains = listOf(fields[2].second)),
            rule.copy(domainSuffixes = listOf(fields[3].second)),
            rule.copy(ipCidrs = listOf(fields[4].second)),
        )
        val policy = mutableStateOf(RoutingPolicyModel(rules = listOf(variants.first())))
        val changes = mutableListOf<RoutingPolicyModel>()
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = emptyList(),
                    onPolicyChange = {
                        changes += it
                        policy.value = it
                    },
                    onImportJson = {},
                    onExport = {},
                )
            }
        }

        fields.forEachIndexed { index, (label, value) ->
            val next = (index + 1) % fields.size
            val before = changes.size
            onNodeWithText(label).performTextReplacement("")
            waitForIdle()
            assertEquals(before, changes.size, label)
            assertEquals(variants[index], policy.value.rules.single(), label)
            onNodeWithText(label).performTextReplacement(value)
            onNodeWithText(fields[next].first).performTextReplacement(fields[next].second)
            waitForIdle()
            onNodeWithText(label).performTextReplacement("")
            waitForIdle()
            assertEquals(variants[next], policy.value.rules.single(), label)
        }
    }

    @Test
    fun disablingEditingLocksOpenImportAndRuleControlsWhileExportRemainsCurrent() = runComposeUiTest {
        val rule = RoutingPolicyRuleModel("primary", 1, processNames = listOf("browser.exe"))
        val policy = mutableStateOf(RoutingPolicyModel(rules = listOf(rule)))
        val editable = mutableStateOf(true)
        val exports = mutableListOf<RoutingPolicyModel>()
        val imports = mutableListOf<String>()
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = emptyList(),
                    editable = editable.value,
                    onPolicyChange = { policy.value = it },
                    onImportJson = { imports += it },
                    onExport = { exports += it },
                )
            }
        }

        onNode(isToggleable()).performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        val disabled = RoutingPolicyModel(rules = listOf(rule.copy(enabled = false)))
        assertEquals(disabled, policy.value)
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).performTextReplacement("{}")
        runOnIdle { editable.value = false }
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.EXPORT).assertIsEnabled().performClick()
        assertEquals(listOf(disabled), exports)
        runOnIdle { editable.value = true }
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).assertIsEnabled().performClick()
        assertEquals(listOf("{}"), imports)
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        runOnIdle { editable.value = false }
        onNode(isToggleable()).assertIsNotEnabled()
        onNodeWithText("Remove").assertIsNotEnabled()
        runOnIdle { editable.value = true }
        onNode(isToggleable()).performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(rule, policy.value.rules.single())
        onNodeWithText("Remove").performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("No routing rules yet").assertExists()
        onNodeWithTag(RoutingPolicyEditorTags.EXPORT).performClick()
        assertEquals(listOf(disabled, RoutingPolicyModel()), exports)
    }
}
