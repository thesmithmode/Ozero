package ru.ozero.app.ui.servers

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corestorage.entity.ServerEntity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServersComparisonScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun emptyAt360Dp() {
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("servers_comparison_viewport")) {
                    ServersScreenContent(ServersUiState.Empty, {}, {}, {}, {}, {})
                }
            }
        }
        val viewport = rule.onNodeWithTag("servers_comparison_viewport").assertIsDisplayed()
        val text = rule.onNodeWithText("Нет серверов. Импортируйте подписку.", useUnmergedTree = true)
            .assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "servers-empty-360.png") }
        logRobolectricRobotoFonts()
        checkEmptyServersText(viewport, text)
    }

    @Test
    fun selectedPairAt360Dp() {
        lateinit var view: View
        val servers = listOf(
            ServerEntity("a", "A", "entry", "vless", "uri-a", 1),
            ServerEntity("b", "B", "exit", "vless", "uri-b", 2),
        )
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("servers_comparison_viewport")) {
                    ServersScreenContent(ServersUiState.Content(servers, "a", "b"), {}, {}, {}, {}, {})
                }
            }
        }
        val viewport = rule.onNodeWithTag("servers_comparison_viewport").assertIsDisplayed()
        rule.onNodeWithText("A/vless → B/vless").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "servers-selected-360.png") }
    }
}
