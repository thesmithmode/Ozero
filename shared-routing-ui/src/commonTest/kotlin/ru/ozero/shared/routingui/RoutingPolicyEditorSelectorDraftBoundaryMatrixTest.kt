package ru.ozero.shared.routingui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class RoutingPolicyEditorSelectorDraftBoundaryMatrixTest {
    @Test
    fun overLimitDraftIsNotAppliedAndCanRecoverWhenReducedToTheLimit() = runComposeUiTest {
        val rule = RoutingPolicyRuleModel(
            id = "browser",
            priority = 10,
            processNames = listOf("browser.exe"),
        )
        val policy = mutableStateOf(RoutingPolicyModel(rules = listOf(rule)))
        val overLimitDraft = List(RoutingPolicyModelLimits.MAX_VALUES_PER_SELECTOR + 1) { "domain-$it.example" }
            .joinToString("\n")

        setContent {
            MaterialTheme {
                RoutingPolicyEditorContent(
                    policy = policy.value,
                    engineOptions = emptyList(),
                    onPolicyChange = { policy.value = it },
                    onImportJson = {},
                    onExport = {},
                )
            }
        }

        onNodeWithText("Exact domains, one per line").performTextReplacement(overLimitDraft)
        assertEquals(emptyList(), policy.value.rules.single().domains)
        assertEquals(listOf("browser.exe"), policy.value.rules.single().processNames)

        val atLimitDraft = List(RoutingPolicyModelLimits.MAX_VALUES_PER_SELECTOR) { "domain-$it.example" }
            .joinToString("\n")
        onNodeWithText("Exact domains, one per line").performTextReplacement(atLimitDraft)

        assertEquals(
            List(RoutingPolicyModelLimits.MAX_VALUES_PER_SELECTOR) { "domain-$it.example" },
            policy.value.rules.single().domains,
        )
    }
}
