package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@OptIn(ExperimentalTestApi::class)
class DesktopRoutingNarrowLayoutTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `group actions leave room for names and opening editor scrolls into view`() = runComposeUiTest {
        val store = DesktopRoutingPolicyStore(root.resolve("policy.json"))
        val groups = (1..8).map {
            RoutingGroup(
                "group$it", "Длинное название группы $it", true, RoutingGroupAction.Direct,
                RoutingGroupSources(domains = listOf("example.org")),
            )
        }
        store.saveConfig(RoutingConfig(groups = groups))
        val state = DesktopRoutingEditorState(store, "Linux")
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(450.dp, 700.dp)) {
                    DesktopRoutingScreen(
                        state, listOf("warp"), DesktopRuleSetStore(root.resolve("ozero/rulesets")),
                        DesktopRoutingChecker { _, _ -> error("Unexpected check") },
                        { emptyList() }, DesktopSplitTunnelMode.ALL, {}, {},
                    )
                }
            }
        }
        onNodeWithText(groups.first().name).performScrollTo()
        val name = onNodeWithText(groups.first().name).fetchSemanticsNode().boundsInRoot
        assertTrue(name.width > 100, "Group name needs usable width")
        val firstGroup = hasTestTag(DesktopRoutingScreenTags.GROUP + groups.first().id)
        val editFirst = onNode(hasText("Изменить") and hasAnyAncestor(firstGroup))
        editFirst.performScrollTo().performClick()
        waitForEditor(hasText(groups.first().name))
        editFirst.performScrollTo().performClick()
        waitForEditor(hasText(groups.first().name))
    }

    @Test
    fun `adding group reveals editor immediately`() = runComposeUiTest {
        val store = DesktopRoutingPolicyStore(root.resolve("policy.json"))
        val state = DesktopRoutingEditorState(store, "Linux")
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(450.dp, 700.dp)) {
                    DesktopRoutingScreen(
                        state, listOf("warp"), DesktopRuleSetStore(root.resolve("ozero/rulesets")),
                        DesktopRoutingChecker { _, _ -> error("Unexpected check") },
                        { emptyList() }, DesktopSplitTunnelMode.ALL, {}, {},
                    )
                }
            }
        }
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        waitForEditor(hasText("Название"))
    }

    private fun androidx.compose.ui.test.ComposeUiTest.waitForEditor(text: SemanticsMatcher) {
        val field = hasSetTextAction() and text
        waitUntil(timeoutMillis = 5_000) {
            mainClock.advanceTimeBy(100)
            onAllNodes(field).fetchSemanticsNodes().size == 1 && onNode(field).isDisplayed()
        }
        onNode(field).assertIsDisplayed()
    }
}
