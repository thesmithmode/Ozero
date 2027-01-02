package ru.ozero.app.ui.servers

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedServersLayoutMenuTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun fontScaleStacksActionsAtNormalWidthAndDismissedMenuDoesNotSelect() {
        val scale = mutableFloatStateOf(1f)
        val actions = mutableListOf<String>()
        val servers = listOf(
            SharedServer("a", "DE", "both", "vless"),
            SharedServer("b", "NL", "both", "vless"),
        )
        val labels = ServersLabels(
            "Servers", "Back", "Empty", "Entry", "Exit", "Save", "Clear", "Preview", "Unset",
            { entry, entryProtocol, exit, exitProtocol -> "$entry $entryProtocol $exit $exitProtocol" },
        )
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.floatValue)) {
                OzeroTheme {
                    Box(Modifier.size(420.dp, 800.dp)) {
                        SharedServersScreen(
                            state = SharedServersState.Content(servers, "a", "b"),
                            labels = labels,
                            onBack = { actions += "back" },
                            onEntrySelect = { actions += "entry $it" },
                            onExitSelect = { actions += "exit $it" },
                            onSavePair = { actions += "save" },
                            onClearPair = { actions += "clear" },
                        )
                    }
                }
            }
        }
        rule.onNodeWithTag(ServersTestTags.ENTRY_DROPDOWN).performClick()
        rule.onNodeWithTag(ServersTestTags.ENTRY_OPTION_PREFIX + "b").assertExists()
        pressBack()
        rule.onNodeWithTag(ServersTestTags.ENTRY_OPTION_PREFIX + "b").assertDoesNotExist()
        rule.runOnIdle { assertTrue(actions.isEmpty()) }
        rule.onNodeWithTag(ServersTestTags.EXIT_DROPDOWN).performClick()
        rule.onNodeWithTag(ServersTestTags.EXIT_OPTION_PREFIX + "a").performClick()
        rule.onNodeWithTag(ServersTestTags.EXIT_OPTION_PREFIX + "a").assertDoesNotExist()
        rule.runOnIdle { assertEquals(listOf("exit a"), actions) }
        val save = rule.onNodeWithTag(ServersTestTags.SAVE)
        val clear = rule.onNodeWithTag(ServersTestTags.CLEAR)
        save.performScrollTo()
        assertEquals(save.getUnclippedBoundsInRoot().top, clear.getUnclippedBoundsInRoot().top)
        rule.runOnIdle { scale.floatValue = 1.4f }
        clear.performScrollTo()
        assertTrue(clear.getUnclippedBoundsInRoot().top >= save.getUnclippedBoundsInRoot().bottom)
        clear.performClick()
        rule.runOnIdle { assertEquals(listOf("exit a", "clear"), actions) }
    }
}
