package ru.ozero.app.ui.logs

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedLogActionsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun exportUsesVisibleEntriesAndClearDisablesBothActions() {
        var entries by mutableStateOf(listOf("First entry", "Second entry"))
        var exported = emptyList<String>()
        val colors = LogVisualColors(
            Color.Blue, Color.White, Color.Gray, Color.Gray, Color.Gray, Color.Black, Color.Black, Color.White,
        )
        rule.setContent {
            OzeroTheme {
                SharedLogsScreen(
                    state = SharedLogsState(entries, emptyList(), "", emptyList(), "", "Empty log"),
                    actions = SharedLogsActions({}, {}),
                    colors = colors,
                    emptyColor = Color.Gray,
                    key = { _, line -> line },
                    footer = {
                        SharedLogFooter(
                            state = LogFooterState(
                                "Count ${entries.size}", "Export", "Clear", entries.isNotEmpty(), entries.isNotEmpty(),
                            ),
                            actions = LogFooterActions({ exported = entries }, { entries = emptyList() }),
                            colors = colors,
                            dangerColor = Color.Red,
                        )
                    },
                    row = { Text(it) },
                )
            }
        }
        rule.onNodeWithText("Second entry").assertIsDisplayed()
        rule.onNodeWithText("Export").performClick()
        rule.onNodeWithText("Clear").performClick()
        rule.onNodeWithText("Second entry").assertDoesNotExist()
        rule.onNodeWithText("Empty log").assertIsDisplayed()
        rule.onNodeWithText("Count 0").assertIsDisplayed()
        rule.onNodeWithText("Export").assertIsNotEnabled()
        rule.onNodeWithText("Clear").assertIsNotEnabled()
        assertEquals(listOf("First entry", "Second entry"), exported)
    }
}
