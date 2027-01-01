package ru.ozero.app.ui.logs

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.settings.SettingsOverviewLink
import ru.ozero.app.ui.settings.SettingsOverviewLinks
import ru.ozero.app.ui.settings.SettingsOverviewLinksContent
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h960dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedDefaultsRecompositionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun footerDefaultTagsAndUpdatedActions() {
        val changed = mutableStateOf(false)
        val calls = mutableListOf<String>()
        val colors = LogVisualColors(
            Color.Green, Color.Black, Color.Gray, Color.Gray, Color.Gray, Color.Cyan, Color.White, Color.Black,
        )
        compose.setContent {
            OzeroTheme {
                val suffix = if (changed.value) "new" else "old"
                SharedLogFooter(
                    LogFooterState("Count", "Export", "Clear"),
                    LogFooterActions({ calls += "export-$suffix" }, { calls += "clear-$suffix" }),
                    colors, Color.Red,
                )
            }
        }
        compose.onNodeWithText("Export").performClick()
        compose.runOnIdle { changed.value = true }
        compose.onNodeWithText("Clear").performClick()
        compose.runOnIdle { assertEquals(listOf("export-old", "clear-new"), calls) }
    }

    @Test
    fun logsDefaultsAndExplicitFeedbackUseCurrentActions() {
        val changed = mutableStateOf(false)
        val calls = mutableListOf<String>()
        val labels = SharedLogsLabels("Logs", "Back", "Copy", "Share", "Clear", "Export", "Count")
        val state = SharedLogsState<String>(emptyList(), emptyList(), "", emptyList(), "", "No entries")
        compose.setContent {
            OzeroTheme {
                val suffix = if (changed.value) "new" else "old"
                val actions = SharedLogsActions({}, {}, {}, {}, { calls += "clear-$suffix" })
                if (changed.value) {
                    SharedLogsScreen(
                        labels, { calls += "back-$suffix" }, state, actions, { _, item -> item },
                        { SharedLogsEntry("", "", "", it) }, Modifier.testTag("screen"), "Saved",
                    )
                } else {
                    SharedLogsScreen(
                        labels, { calls += "back-$suffix" }, state, actions, { _, item -> item },
                        { SharedLogsEntry("", "", "", it) },
                    )
                }
            }
        }
        compose.onNodeWithText("No entries").assertIsDisplayed()
        compose.onNodeWithTag("logs_back").performClick()
        compose.runOnIdle { changed.value = true }
        compose.onNodeWithTag("screen").assertExists()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onNodeWithTag("logs_clear_top").performClick()
        compose.runOnIdle { assertEquals(listOf("back-old", "clear-new"), calls) }
    }

    @Test
    fun overviewLogsTagAndActionFollowRecomposition() {
        val changed = mutableStateOf(false)
        val calls = mutableListOf<String>()
        compose.setContent {
            OzeroTheme {
                val suffix = if (changed.value) "new" else "old"
                fun link(title: String) = SettingsOverviewLink(title, "summary", {})
                val logs = if (changed.value) {
                    SettingsOverviewLink("Logs", "summary", { calls += suffix }, "logs-link")
                } else {
                    SettingsOverviewLink("Logs", "summary", { calls += suffix })
                }
                Column {
                    SettingsOverviewLinksContent(
                        SettingsOverviewLinks(
                            link("History"), link("Backup"), link("Language"), logs, link("About"), "About heading",
                        ),
                    )
                }
            }
        }
        compose.onNodeWithText("Logs").performClick()
        compose.runOnIdle { changed.value = true }
        compose.onNodeWithTag("logs-link").performClick()
        compose.runOnIdle { assertEquals(listOf("old", "new"), calls) }
    }
}
