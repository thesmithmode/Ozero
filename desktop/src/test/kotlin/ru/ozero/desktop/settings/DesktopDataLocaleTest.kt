package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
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
import ru.ozero.desktop.DesktopBackupScreen
import ru.ozero.desktop.DesktopLogsScreen
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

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
                    DesktopBackupScreen(message = null, busy = false, onExport = {}, onImport = restored::add)
                }
            }
        }
        onNodeWithText(label("desktop_backup_title")).assertIsDisplayed()
        onNodeWithText(label("desktop_backup_password_warning")).assertIsDisplayed()
        onNodeWithText(label("desktop_backup_categories_count", 3, 4)).assertIsDisplayed()
        onNodeWithTag("backup-categories").performClick()
        onNodeWithText(label("desktop_backup_categories_title")).assertIsDisplayed()
        onNodeWithText(label("desktop_backup_gfvpn_warning")).assertExists()
        onNodeWithText(label("backup_cancel")).performClick()
        onNodeWithText(label("backup_import_button")).performClick()
        onNodeWithText(label("desktop_backup_replace_title")).assertIsDisplayed()
        onNodeWithText(label("desktop_backup_restore_scope")).assertIsDisplayed()
        assertTrue(restored.isEmpty())
        onNodeWithText(label("desktop_backup_continue_import")).performClick()
        runOnIdle { assertEquals(listOf(BackupCategory.standard), restored) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["en", "ja"])
    fun `log view labels and destructive confirmation follow selected locale`(language: String) = runComposeUiTest {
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
        onNodeWithText(label("desktop_logs_copy_all")).assertIsDisplayed()
        onNodeWithText(label("desktop_logs_file", "/fixture/log")).assertExists()
        assertTrue(onAllNodesWithText(label("desktop_logs_info")).fetchSemanticsNodes().size >= 2)
        onNodeWithText(label("desktop_logs_warn")).assertIsDisplayed()
        onNodeWithText(label("logs_clear_cd")).performClick()
        onNodeWithText(label("desktop_logs_clear_message")).assertIsDisplayed()
        assertEquals(0, clears)
        onNodeWithText(label("desktop_logs_clear_confirm")).performClick()
        runOnIdle { assertEquals(1, clears) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["en", "ja"])
    fun `traffic notes and sort labels follow locale`(language: String) = runComposeUiTest {
        fun label(key: String, vararg args: Any) = DesktopStrings.get(key, language, *args)
        val stopped = DesktopWarpConnection.Snapshot(
            state = DesktopWarpConnection.State.STOPPED,
            operationPending = false,
            errorMessage = null,
            activeProfileName = null,
            peerHandshakeConfirmed = false,
            receivedBytes = null,
            sentBytes = null,
        )
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                Box(Modifier.size(560.dp, 800.dp)) {
                    DesktopTrafficStatsScreen(sessions = emptyList(), liveWarpSnapshot = stopped)
                }
            }
        }
        onNodeWithText(label("desktop_stats_counter_scope")).assertIsDisplayed()
        onNodeWithText(label("desktop_stats_no_history")).assertIsDisplayed()
        val history = label("stats_history_title")
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasText(history, substring = true))
        onNodeWithText(history, substring = true).performClick()
        onNodeWithText(label("desktop_stats_empty_period")).assertIsDisplayed()
        onNodeWithText(label("stats_history_sort_cd"), substring = true).performClick()
        onNodeWithText(label("stats_history_sort_time_desc"), substring = true).assertIsDisplayed()
        onNodeWithText(label("stats_history_sort_duration_desc"), substring = true).assertIsDisplayed()
    }
}
