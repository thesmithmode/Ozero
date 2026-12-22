package ru.ozero.shared.routingui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class RoutingPolicyEditorBranchMatrixTest {
    @Test
    fun importPanelRequiresNonblankJsonAndReportsAppliedPayload() = runComposeUiTest {
        val policy = mutableStateOf(policy())
        var imported: String? = null
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = engineOptions(),
                    onPolicyChange = { policy.value = it },
                    onImportJson = { imported = it },
                    onExport = {},
                )
            }
        }

        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assertDoesNotExist()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assertIsDisplayed()
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).performTextInput("  {\"rules\":[]}  ")
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performClick()
        assertEquals("  {\"rules\":[]}  ", imported)

        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assertDoesNotExist()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assertIsDisplayed()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assert(hasText("\"rules\":[]", substring = true))
    }

    @Test
    fun editorActionMatrixSelectsEngineAndClearsEngineForDirectOrBlock() = runComposeUiTest {
        val policy = mutableStateOf(policy())
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = engineOptions(),
                    onPolicyChange = { policy.value = it },
                    onImportJson = {},
                    onExport = {},
                )
            }
        }

        onAllNodesWithText("Engine: Active engine").onFirst().performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("WARP").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "warp"), policy.value.defaultAction)

        onAllNodesWithText("Direct").onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(RoutingPolicyTarget(RoutingPolicyActionKind.DIRECT), policy.value.defaultAction)
        onAllNodesWithText("Block").onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK), policy.value.defaultAction)
        onAllNodesWithText("Engine").onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE), policy.value.defaultAction)
    }

    @Test
    fun staleEngineSelectionFallsBackToActiveEngineAndCanSelectAvailableEngine() = runComposeUiTest {
        val policy = mutableStateOf(
            RoutingPolicyModel(
                defaultAction = RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "removed-engine"),
            ),
        )
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = engineOptions(),
                    onPolicyChange = { policy.value = it },
                    onImportJson = {},
                    onExport = {},
                )
            }
        }

        onAllNodesWithText("Engine: Active engine")
            .onFirst()
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Sing-box").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()

        assertEquals(
            RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "singbox"),
            policy.value.defaultAction,
        )
    }

    @Test
    fun selectorMatrixNormalizesDomainsDeduplicatesAndKeepsRuleApplicableOnClear() = runComposeUiTest {
        val policy = mutableStateOf(policy())
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = engineOptions(),
                    onPolicyChange = { policy.value = it },
                    onImportJson = {},
                    onExport = {},
                )
            }
        }

        onNodeWithText("Exact domains, one per line")
            .performTextInput("EXAMPLE.ORG.\nexample.org\nMedia.Example.Org")
        assertEquals(listOf("example.org", "media.example.org"), policy.value.rules.single().domains)

        onNodeWithText("Domain suffixes, one per line").performTextInput(".MEDIA.EXAMPLE.ORG.\nmedia.example.org")
        assertEquals(listOf("media.example.org"), policy.value.rules.single().domainSuffixes)

        onNodeWithText("Exact domains, one per line").performTextReplacement("")
        assertEquals(emptyList<String>(), policy.value.rules.single().domains)
        assertEquals(listOf("browser.exe"), policy.value.rules.single().processNames)
        onNodeWithTag(RoutingPolicyEditorTags.RULE_PREFIX + "browser").assertIsDisplayed()
    }

    @Test
    fun priorityInputUpdatesOnlyForValidBoundsAndReadOnlyFieldsStayDisabled() = runComposeUiTest {
        val policy = mutableStateOf(policy())
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = engineOptions(),
                    onPolicyChange = { policy.value = it },
                    onImportJson = {},
                    onExport = {},
                )
            }
        }

        onNodeWithText("Priority").performTextReplacement("100001")
        assertEquals(5, policy.value.rules.single().priority)
        onNodeWithText("Priority").performTextReplacement("100000")
        assertEquals(100_000, policy.value.rules.single().priority)
        onNodeWithText("Priority").performTextReplacement("-1")
        assertEquals(100_000, policy.value.rules.single().priority)
    }

    @Test
    fun readOnlyRuleFieldsDisableImportAndAddition() = runComposeUiTest {
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy(),
                    engineOptions = engineOptions(),
                    editable = false,
                    onPolicyChange = { error("read-only policy changed") },
                    onImportJson = { error("read-only policy imported") },
                    onExport = {},
                )
            }
        }
        onNodeWithText("Priority").assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).assertIsNotEnabled()
    }

    @Test
    fun ruleLimitDisablesAdditionAndExportStillSeesCurrentSnapshot() = runComposeUiTest {
        val rules = List(RoutingPolicyModelLimits.MAX_RULES) { index ->
            RoutingPolicyRuleModel(
                id = "rule-$index",
                priority = index,
                processNames = listOf("process-$index"),
            )
        }
        val current = RoutingPolicyModel(rules = rules)
        var exported: RoutingPolicyModel? = null
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = current,
                    engineOptions = engineOptions(),
                    onPolicyChange = { error("full policy must not add another rule") },
                    onImportJson = {},
                    onExport = { exported = it },
                )
            }
        }

        onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.EXPORT).performClick()
        assertEquals(current, exported)
    }

    private fun policy() = RoutingPolicyModel(
        rules = listOf(
            RoutingPolicyRuleModel(
                id = "browser",
                priority = 5,
                processNames = listOf("browser.exe"),
            ),
        ),
    )

    private fun engineOptions() = listOf(
        RoutingEngineOption("warp", "WARP"),
        RoutingEngineOption("singbox", "Sing-box"),
        RoutingEngineOption("warp", "Duplicate WARP"),
        RoutingEngineOption(null, "Ignored null option"),
    )
}
