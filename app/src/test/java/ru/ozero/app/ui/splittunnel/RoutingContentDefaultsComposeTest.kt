package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewLabels
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.RoutingPolicyEditorContent
import ru.ozero.shared.routingui.RoutingPolicyEditorLabels
import ru.ozero.shared.routingui.RoutingPolicyEditorTags
import ru.ozero.shared.routingui.RoutingPolicyModel
import ru.ozero.shared.routingui.SplitTunnelContent
import ru.ozero.shared.routingui.SplitTunnelContentLabels
import ru.ozero.shared.routingui.SplitTunnelContentTags
import ru.ozero.shared.routingui.SplitTunnelPresentation

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingContentDefaultsComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun policyDefaultsAndExplicitLabelsRespondToEditableChanges() {
        val explicit = mutableStateOf(false)
        val editable = mutableStateOf(true)
        compose.setContent {
            OzeroTheme {
                if (explicit.value) {
                    RoutingPolicyEditorContent(
                        policy = RoutingPolicyModel(), engineOptions = emptyList(),
                        labels = RoutingPolicyEditorLabels(title = "Custom policy"), editable = editable.value,
                        onPolicyChange = {}, onImportJson = {}, onExport = {},
                        modifier = Modifier.testTag("custom-policy"),
                    )
                } else {
                    RoutingPolicyEditorContent(
                        policy = RoutingPolicyModel(), engineOptions = emptyList(),
                        onPolicyChange = {}, onImportJson = {}, onExport = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Routing rules").assertExists()
        compose.onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).assertIsEnabled()
        compose.runOnIdle {
            explicit.value = true
            editable.value = false
        }
        compose.onNodeWithText("Custom policy").assertExists()
        compose.onNodeWithTag("custom-policy").assertExists()
        compose.onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).assertIsNotEnabled()
        compose.runOnIdle { editable.value = true }
        compose.onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).assertIsEnabled()
    }

    @Test
    fun previewDefaultsAndExplicitCallbackUpdateAfterKeyChanges() {
        val explicit = mutableStateOf(false)
        val key = mutableStateOf(1)
        compose.setContent {
            OzeroTheme {
                if (explicit.value) {
                    RoutingRulePreviewCard(
                        config = RoutingConfig(), preview = { _, domain -> "Result $domain" }, previewKey = key.value,
                        labels = RoutingRulePreviewLabels(title = "Custom preview", languageTag = "en"),
                    )
                } else {
                    RoutingRulePreviewCard(config = RoutingConfig())
                }
            }
        }
        compose.onNodeWithTag("routing_rule_preview_domain").assertExists()
        compose.runOnIdle { explicit.value = true }
        compose.onNodeWithText("Custom preview").assertExists()
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
        compose.onNodeWithText("Check").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Result example.org").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("routing_rule_preview_result").assertExists()
        compose.runOnIdle { key.value = 2 }
        compose.onNodeWithTag("routing_rule_preview_result").assertDoesNotExist()
        compose.onNodeWithText("Check").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Result example.org").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun splitTunnelDefaultsAndExplicitLoadingFollowRecomposition() {
        val loading = mutableStateOf(false)
        val explicit = mutableStateOf(false)
        val options = listOf(RoutingModeOption("allowlist", "Allow", "Allowed apps"))
        val labels = SplitTunnelContentLabels(
            "Search", "No apps", "System", "Disabled", "Unavailable", "Selected", "Available", "Unavailable mode",
        )
        compose.setContent {
            OzeroTheme {
                if (explicit.value) {
                    SplitTunnelContent(
                        options, "allowlist", "", emptyList(), 0, true, labels, {}, {}, { _, _ -> },
                        presentation = SplitTunnelPresentation(loading = loading.value),
                        modifier = Modifier.testTag("custom-split"),
                    )
                } else {
                    SplitTunnelContent(options, "allowlist", "", emptyList(), 0, true, labels, {}, {}, { _, _ -> })
                }
            }
        }
        compose.onNodeWithTag(SplitTunnelContentTags.SEARCH).assertIsEnabled()
        compose.onNodeWithText("No apps").assertExists()
        compose.runOnIdle {
            explicit.value = true
            loading.value = true
        }
        compose.onNodeWithTag("custom-split").assertExists()
        compose.onNodeWithTag(SplitTunnelContentTags.LOADING).assertExists()
        compose.onNodeWithTag(SplitTunnelContentTags.SEARCH).assertDoesNotExist()
        compose.runOnIdle { loading.value = false }
        compose.onNodeWithTag(SplitTunnelContentTags.SEARCH).assertIsEnabled()
        compose.onNodeWithText("No apps").assertExists()
    }
}
