package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopBackupPreview
import ru.ozero.desktop.DesktopBackupScreen
import ru.ozero.desktop.DesktopLogsScreen
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
internal class DesktopDataLocaleTest {
    @ParameterizedTest
    @ValueSource(strings = ["en", "ja"])
    fun `backup and secret warnings follow locale`(language: String) = runComposeUiTest {
        fun label(key: String, vararg args: Any) = DesktopStrings.get(key, language, *args)
        val restored = mutableListOf<Set<BackupCategory>>()
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopBackupScreen(message = null, busy = false, onExport = {}, onImport = {
                        it(DesktopBackupPreview(BackupCategory.standard, restored::add))
                    })
                }
            }
        }
        onNodeWithText(label("backup_warning")).assertIsDisplayed()
        onNodeWithText(label("backup_export_button")).performClick()
        onNodeWithText(label("backup_select_export_title")).assertIsDisplayed()
        onNodeWithText(label("desktop_backup_category_gfvpn")).assertExists()
        onNodeWithText(label("backup_cancel")).performClick()
        onNodeWithText(label("backup_import_button")).performClick()
        onNodeWithText(label("backup_select_import_title")).assertIsDisplayed()
        assertTrue(restored.isEmpty())
        onNodeWithText(label("backup_confirm")).performClick()
        runOnIdle { assertEquals(listOf(BackupCategory.standard), restored) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["en", "ja"])
    fun `log view labels and clear action follow selected locale`(language: String) = runComposeUiTest {
        fun label(key: String, vararg args: Any) = DesktopStrings.get(key, language, *args)
        var clears = 0
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopLogsScreen(
                        entries = listOf("2026-01-01T00:00:00Z INFO [Fixture] Synthetic log"),
                        error = null, actionMessage = null, logLocation = "/fixture/log",
                        onRefresh = {}, onClear = { clears++ }, onCopy = {}, onExport = {},
                    )
                }
            }
        }
        onNodeWithText(label("logs_title")).assertIsDisplayed()
        onNodeWithText(label("logs_copy")).assertIsDisplayed()
        onNodeWithTag("logs_filter_INFO").assertExists()
        onNodeWithTag("logs_clear_top").performClick()
        onNodeWithText(label("desktop_logs_clear_message")).assertDoesNotExist()
        runOnIdle { assertEquals(1, clears) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["en", "ja"])
    fun `traffic totals and sort labels follow locale`(language: String) = runComposeUiTest {
        fun label(key: String, vararg args: Any) = DesktopStrings.get(key, language, *args)
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopTrafficStatsScreen(sessions = emptyList())
                }
            }
        }
        onNodeWithText(label("stats_traffic_title")).assertIsDisplayed()
        onNodeWithText("0 ${label("stats_traffic_sessions")}").assertIsDisplayed()
        onNodeWithText(label("desktop_stats_counter_scope")).assertDoesNotExist()
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasTestTag("sessions_toggle"))
        onNodeWithText(label("stats_traffic_sessions")).performClick()
        onNodeWithText(label("desktop_stats_empty_period")).assertDoesNotExist()
        onNodeWithContentDescription(label("stats_history_sort_cd")).performClick()
        onNodeWithText(label("stats_history_sort_time_desc"), substring = true).assertIsDisplayed()
        onNodeWithText(label("stats_history_sort_duration_desc"), substring = true).assertIsDisplayed()
    }
}
