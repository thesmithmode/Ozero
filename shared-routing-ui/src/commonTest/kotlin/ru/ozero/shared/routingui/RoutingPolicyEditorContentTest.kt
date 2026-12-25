package ru.ozero.shared.routingui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class RoutingPolicyEditorContentTest {
    @Test
    fun addingRuleAndExportingReportTheCurrentPolicy() = runComposeUiTest {
        val policy = mutableStateOf(RoutingPolicyModel())
        var exported: RoutingPolicyModel? = null
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = engineOptions(),
                    onPolicyChange = { policy.value = it },
                    onImportJson = {},
                    onExport = { exported = it },
                )
            }
        }

        onNodeWithText("No routing rules yet").assertExists()
        onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performClick()

        assertEquals(1, policy.value.rules.size)
        assertEquals(false, policy.value.rules.single().enabled)
        assertEquals(listOf("ozero-new-rule"), policy.value.rules.single().processNames)
        onNodeWithTag(RoutingPolicyEditorTags.EXPORT).performClick()
        assertEquals(policy.value, exported)
    }

    @Test
    fun defaultActionAndSelectorEditsUpdateThePolicyModel() = runComposeUiTest {
        val initialRule = RoutingPolicyRuleModel(
            id = "browser",
            priority = 5,
            processNames = listOf("browser.exe"),
        )
        val policy = mutableStateOf(RoutingPolicyModel(rules = listOf(initialRule)))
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

        onAllNodesWithText("Direct").onFirst().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(RoutingPolicyActionKind.DIRECT, policy.value.defaultAction.kind)

        onNodeWithText("Exact domains, one per line").performTextReplacement("EXAMPLE.ORG.")
        assertEquals(listOf("example.org"), policy.value.rules.single().domains)
    }

    @Test
    fun readOnlyEditorDisablesImportAndRuleCreationButAllowsExport() = runComposeUiTest {
        val policy = RoutingPolicyModel(
            rules = listOf(
                RoutingPolicyRuleModel(id = "browser", priority = 5, processNames = listOf("browser.exe")),
            ),
        )
        var exported: RoutingPolicyModel? = null
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy,
                    engineOptions = engineOptions(),
                    editable = false,
                    onPolicyChange = { error("Read-only policy cannot be changed") },
                    onImportJson = { error("Read-only policy cannot be imported") },
                    onExport = { exported = it },
                )
            }
        }

        onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.EXPORT).performClick()
        assertEquals(policy, exported)
    }

    @Test
    fun importPanelValidatesInputCallsImportAndCanBeClosed() = runComposeUiTest {
        val policy = RoutingPolicyModel()
        var imported: String? = null
        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy,
                    engineOptions = engineOptions(),
                    onPolicyChange = {},
                    onImportJson = { imported = it },
                    onExport = {},
                )
            }
        }

        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).performTextInput("{\"rules\": []}")
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performClick()
        assertEquals("{\"rules\": []}", imported)
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assertDoesNotExist()
        onNodeWithText("No routing rules yet").assertExists()
    }

    private fun engineOptions() = listOf(RoutingEngineOption("warp", "WARP"))
}
