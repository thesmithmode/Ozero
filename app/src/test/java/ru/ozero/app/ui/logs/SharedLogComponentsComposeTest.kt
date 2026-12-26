package ru.ozero.app.ui.logs

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.LogSanitizer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedLogComponentsComposeTest {
    @get:Rule val compose = createComposeRule()
    private val colors = LogVisualColors(
        selectedBackground = Color.Green,
        selectedText = Color.Black,
        secondaryText = Color.LightGray,
        border = Color.Gray,
        time = Color.LightGray,
        component = Color.Cyan,
        message = Color.White,
        panel = Color.DarkGray,
    )

    @Test
    fun filtersSwitchBetweenScrollableAndWrappedRowsAndDispatchTheSelectedKey() {
        val wrapped = mutableStateOf(false)
        val selected = mutableStateOf("all")
        val actions = mutableListOf<String>()
        compose.setContent {
            OzeroTheme {
                SharedLogFilterRow(
                    items = listOf(LogFilterOption("all", "All"), LogFilterOption("error", "Error", "error-chip")),
                    selected = selected.value,
                    colors = colors,
                    onPick = {
                        actions += it
                        selected.value = it
                    },
                    wrap = wrapped.value,
                )
            }
        }
        compose.onNodeWithText("All").assertIsDisplayed()
        compose.onNodeWithTag("error-chip").performClick()
        compose.runOnIdle { wrapped.value = true }
        compose.onNodeWithText("All").performClick()
        assertEquals(listOf("error", "all"), actions)
    }

    @Test
    fun rowsKeepMaskedMessageBoundedInInlineAndBothStackedLayouts() {
        val layout = mutableStateOf(LogEntryLayout(false, false, 72.dp, 80.dp, 40.dp, 2, 4, 1))
        val safe = LogSanitizer.sanitize("vless://secret@example.invalid connection error")
        assertFalse(safe.contains("secret"))
        compose.setContent {
            OzeroTheme {
                SharedLogPanel(colors) {
                    Box(Modifier.size(360.dp, 300.dp).testTag("log-viewport")) {
                        SharedLogEntryRow(
                            entry = LogEntryPresentation("12:00:00.000", "Engine", "ERROR", Color.Red, safe),
                            layout = layout.value,
                            colors = colors,
                        )
                    }
                }
            }
        }
        fun checkRow() {
            val viewport = compose.onNodeWithTag("log-viewport").getUnclippedBoundsInRoot()
            val message = compose.onNodeWithText(safe).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(message.left >= viewport.left && message.right <= viewport.right)
            compose.onNodeWithText("Engine").assertIsDisplayed()
        }
        checkRow()
        compose.runOnIdle { layout.value = layout.value.copy(stacked = true, wrapMetadata = false) }
        checkRow()
        compose.runOnIdle { layout.value = layout.value.copy(wrapMetadata = true) }
        checkRow()
    }

    @Test
    fun footerKeepsActionsAccessibleAcrossFontScaleTagsAndDisabledStates() {
        val largeFont = mutableStateOf(false)
        val enabled = mutableStateOf(true)
        val tagged = mutableStateOf(false)
        val actions = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, if (largeFont.value) 1.4f else 1f)) {
                OzeroTheme {
                    SharedLogFooter(
                        state = LogFooterState("1 / 2", "Export", "Clear", enabled.value, enabled.value),
                        actions = LogFooterActions({ actions += "export" }, { actions += "clear" }),
                        colors = colors,
                        dangerColor = Color.Red,
                        tags = if (tagged.value) LogFooterTags("export", "clear") else LogFooterTags(),
                    )
                }
            }
        }
        compose.onNodeWithText("Export").assertIsEnabled().performClick()
        compose.onNodeWithText("Clear").assertIsEnabled().performClick()
        compose.runOnIdle {
            largeFont.value = true
            tagged.value = true
            enabled.value = false
        }
        val count = compose.onNodeWithText("1 / 2").assertIsDisplayed().getUnclippedBoundsInRoot()
        val export = compose.onNodeWithTag("export").assertIsNotEnabled().getUnclippedBoundsInRoot()
        compose.onNodeWithTag("clear").assertIsNotEnabled()
        assertTrue(count.bottom <= export.top)
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithTag("export").assertIsEnabled().performClick()
        compose.onNodeWithTag("clear").assertIsEnabled().performClick()
        assertEquals(listOf("export", "clear", "export", "clear"), actions)
    }

    @Test
    fun explicitContainersAndPartialFooterTagsKeepControlsIndependent() {
        val mode = mutableStateOf(false)
        val actions = mutableListOf<String>()
        compose.setContent {
            OzeroTheme {
                androidx.compose.foundation.layout.Column {
                    SharedLogFilterRow(
                        items = listOf(LogFilterOption("error", "Error")),
                        selected = "error",
                        colors = colors,
                        onPick = { actions += it },
                        modifier = Modifier.testTag("filters"),
                    )
                    SharedLogFooter(
                        state = LogFooterState("2 / 2", "Export", "Clear"),
                        actions = LogFooterActions({ actions += "export" }, { actions += "clear" }),
                        colors = colors,
                        dangerColor = Color.Red,
                        modifier = Modifier.testTag("footer"),
                        tags = if (mode.value) {
                            LogFooterTags(clear = "clear")
                        } else {
                            LogFooterTags(export = "export")
                        },
                    )
                }
            }
        }
        compose.onNodeWithTag("filters").assertIsDisplayed()
        compose.onNodeWithTag("footer").assertIsDisplayed()
        compose.onNodeWithText("Error").performClick()
        compose.onNodeWithTag("export").assertIsEnabled().performClick()
        compose.runOnIdle { mode.value = true }
        compose.onNodeWithTag("clear").assertIsEnabled().performClick()
        compose.onNodeWithTag("export").assertDoesNotExist()
        assertEquals(listOf("error", "export", "clear"), actions)
    }
}
