package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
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
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingPreviewBranchesComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun defaultRouteShowsEachConfiguredActionAfterPolicyChanges() {
        val config = mutableStateOf(RoutingConfig(privateDirect = false))
        compose.setContent {
            OzeroTheme { RoutingRulePreviewCard(config.value, labels = RoutingRulePreviewLabels(languageTag = "en")) }
        }
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
        val actions = listOf(
            RoutingGroupAction.Auto to "Current engine",
            RoutingGroupAction.Direct to "Direct",
            RoutingGroupAction.Block to "Block",
            RoutingGroupAction.engine("warp") to "Engine warp",
        )
        actions.forEach { (action, label) ->
            compose.runOnIdle { config.value = config.value.copy(finalAction = action) }
            compose.onNodeWithText("Check").performClick()
            val expected = "No groups matched → $label"
            compose.waitUntil(5_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(expected).assertExists()
        }
    }

    @Test
    fun previewExplainsAllMissingConnectionContextInSelectedLanguage() {
        val group = RoutingGroup(
            id = "context",
            name = "Context",
            enabled = true,
            action = RoutingGroupAction.Block,
            sources = RoutingGroupSources(
                domainRegexes = listOf("example.*"),
                ipCidrs = listOf("192.0.2.0/24"),
                ports = listOf(443),
                networks = listOf(RoutingNetwork.TCP),
                protocols = listOf("tls"),
                processNames = listOf("example.app"),
                userIds = listOf(1000),
            ),
        )
        compose.setContent {
            OzeroTheme {
                RoutingRulePreviewCard(
                    RoutingConfig(groups = listOf(group)),
                    labels = RoutingRulePreviewLabels(languageTag = "en"),
                )
            }
        }
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
        compose.onNodeWithText("Check").performClick()
        val expected = "Group 1: Context. The result cannot be determined from a domain alone. Required data: " +
            "regular expression, IP address, port, TCP/UDP network, protocol, application, user."
        compose.waitUntil(5_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(expected).assertExists()
    }
}
