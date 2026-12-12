package ru.ozero.app.ui.logs

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1100dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LogRowsLiveUpdatesTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val levelRows = LogLevel.entries.mapIndexed { index, level ->
        LogEntry(index * 1000L, level, "ComponentLongName", 1, "message-$level")
    }
    private val state = mutableStateOf(LogsUiState(entries = levelRows))
    private val scale = mutableStateOf(1f)
    private val events = mutableListOf<String>()

    private fun render() {
        rule.setContent {
            val snapshot = state.value
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme {
                    LogsScreenContent(
                        state = snapshot,
                        onBack = { events += "back" },
                        onClear = {
                            events += "clear:${snapshot.entries.size}"
                            state.value = LogsUiState()
                        },
                        onCopyAll = { "" },
                        onCopyFiltered = { "" },
                        onCreateFilteredFile = { level, reply ->
                            events += "export:$level:${snapshot.entries.size}"
                            reply(null)
                        },
                        onTagFilter = { state.value = snapshot.copy(tagFilter = it) },
                        onLevelFilter = { state.value = snapshot.copy(levelFilter = it) },
                    )
                }
            }
        }
    }

    private fun tag(value: String) = rule.onNodeWithTag(value)

    private fun count(filtered: Int, total: Int) {
        rule.onNodeWithText(rule.activity.getString(R.string.logs_footer_fmt, filtered, total)).assertIsDisplayed()
    }

    @Test
    fun changingSeverityAndFontScalePreservesTagSelectionAndCorrectFooterCounts() {
        val extra = LogEntry(8000, LogLevel.ERROR, "Other", 2, "outside selection")
        state.value = LogsUiState(entries = levelRows + extra)
        render()
        tag(LogsScreenTestTags.filterChip("ComponentLongName")).performClick()
        for ((index, level) in LogLevel.entries.withIndex()) {
            rule.runOnIdle { scale.value = if (index % 2 == 0) 1.2f else 1f }
            tag(LogsScreenTestTags.filterChip(level.name)).performClick()
            count(5 - index, 6)
            rule.onNodeWithText(extra.message).assertDoesNotExist()
            for ((position, row) in levelRows.withIndex()) {
                val event = rule.onNodeWithText(row.message)
                if (position < index) event.assertDoesNotExist() else event.assertIsDisplayed()
            }
            rule.onAllNodesWithText("ComponentLon").assertCountEquals(5 - index)
        }
        tag(LogsScreenTestTags.filterChip("Other")).performClick()
        rule.onNodeWithText(extra.message).assertIsDisplayed()
        count(1, 6)
        tag(LogsScreenTestTags.CLEAR_FOOTER).performClick()
        count(0, 0)
        rule.onNodeWithText(rule.activity.getString(R.string.logs_empty)).assertIsDisplayed()
        rule.runOnIdle { assertEquals(listOf("clear:6"), events) }
    }

    @Test
    fun sameTimestampAndMessagePrefixCanBeReplacedWithoutShowingStaleText() {
        val row = levelRows.last().copy(message = "same twenty symbols: first")
        val duplicate = row.copy(message = "same twenty symbols: second")
        state.value = LogsUiState(entries = listOf(row, duplicate))
        render()
        val shared = LogsScreenTestTags.logRow(row)
        rule.onAllNodesWithTag(shared).assertCountEquals(2)
        val replacement = row.copy(message = "same twenty symbols: replacement")
        rule.runOnIdle { state.value = state.value.copy(entries = listOf(replacement, duplicate)) }
        rule.onNodeWithText(row.message).assertDoesNotExist()
        rule.onNodeWithText(replacement.message).assertIsDisplayed()
        rule.onNodeWithText(duplicate.message).assertIsDisplayed()
        rule.runOnIdle {
            scale.value = 1.35f
            state.value = state.value.copy(entries = listOf(duplicate, replacement))
        }
        rule.onAllNodesWithTag(shared).assertCountEquals(2)
        count(2, 2)
        tag(LogsScreenTestTags.CLEAR_TOP).performClick()
        rule.onAllNodesWithTag(shared).assertCountEquals(0)
        rule.runOnIdle { assertEquals(listOf("clear:2"), events) }
    }

    @Test
    fun openExportMenuUsesCurrentSnapshotEvenWhenActionsMoveToNewRow() {
        render()
        tag(LogsScreenTestTags.EXPORT_FOOTER).performClick()
        val warn = rule.onNode(hasAnyAncestor(isPopup()) and hasText("WARN"))
        warn.assertIsDisplayed()
        rule.runOnIdle {
            state.value = LogsUiState(entries = levelRows.takeLast(2))
            scale.value = 1.25f
        }
        warn.performClick()
        warn.assertDoesNotExist()
        count(2, 2)
        tag(LogsScreenTestTags.SHARE_MENU).performClick()
        rule.runOnIdle { state.value = LogsUiState() }
        rule.onNode(hasAnyAncestor(isPopup()) and hasText("TRACE")).performClick()
        tag(LogsScreenTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(listOf("export:WARN:2", "export:TRACE:0", "back"), events) }
    }
}
