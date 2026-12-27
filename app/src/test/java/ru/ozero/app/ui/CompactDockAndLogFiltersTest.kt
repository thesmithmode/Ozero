package ru.ozero.app.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.components.BottomDock
import ru.ozero.app.ui.components.DockTab
import ru.ozero.app.ui.logs.LogsScreenContent
import ru.ozero.app.ui.logs.LogsScreenTestTags
import ru.ozero.app.ui.logs.LogsUiState
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w460dp-h760dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompactDockAndLogFiltersTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun russianTabsKeepCompleteLabelsAndTheirOriginalActions() {
        val width = mutableStateOf(320.dp)
        val scale = mutableStateOf(1f)
        val actions = mutableListOf<String>()
        val tabs = listOf("Главная", "Параметры", "Туннелирование", "Настройки").mapIndexed { index, text ->
            DockTab("tab_$index", Icons.Default.Home, text)
        }
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme {
                    BottomDock(
                        tabs, "tab_0", actions::add,
                        modifier = Modifier.width(width.value).padding(horizontal = 16.dp),
                        adaptiveLabels = width.value < 360.dp || scale.value > 1f,
                    )
                }
            }
        }
        for (size in listOf(320.dp, 340.dp, 460.dp)) {
            for (font in listOf(1f, 1.5f, 2f)) {
                rule.runOnIdle {
                    width.value = size
                    scale.value = font
                }
                val bounds = tabs.map { rule.onNodeWithText(it.label).getUnclippedBoundsInRoot() }
                if (font == 1f) {
                    val scroll = rule.onNode(hasScrollAction()).fetchSemanticsNode()
                    assertEquals(0f, scroll.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue())
                    assertTrue("$size $bounds", bounds.all { it.left >= 16.dp && it.right <= size - 16.dp })
                }
                bounds.zipWithNext().forEach { (a, b) ->
                    assertEquals(a.top, b.top)
                    assertTrue(a.right < b.left)
                }
                tabs.forEach { tab ->
                    val button = rule.onNodeWithText(tab.label).performScrollTo().assertIsDisplayed()
                    val layouts = mutableListOf<TextLayoutResult>()
                    rule.onNodeWithText(tab.label, useUnmergedTree = true).assertIsDisplayed()
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    val result = layouts.single()
                    assertEquals(1, result.lineCount)
                    assertEquals(tab.label.length, result.getLineEnd(0, visibleEnd = true))
                    assertTrue("${tab.label} $size ×$font", !result.isLineEllipsized(0))
                    assertTrue(result.getLineRight(0) <= result.size.width + 1f)
                    button.performClick()
                    rule.runOnIdle { assertEquals(tab.id, actions.last()) }
                }
            }
        }
    }

    @Test
    fun narrowLogFiltersRemainReachableByScrolling() {
        val actions = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                Box(Modifier.width(120.dp)) {
                    LogsScreenContent(
                        state = LogsUiState(),
                        onBack = {}, onClear = {}, onCopyAll = { "" }, onCopyFiltered = { "" },
                        onCreateFilteredFile = { _, _ -> }, onTagFilter = {}, onLevelFilter = actions::add,
                    )
                }
            }
        }
        rule.onNodeWithTag(LogsScreenTestTags.filterChip("ERROR"))
            .performScrollTo().assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(listOf("ERROR"), actions) }
    }

    @Test
    fun errorFilterIsFullyVisibleAndClickableWithoutScrolling() {
        val width = mutableStateOf(320.dp)
        val scale = mutableStateOf(1f)
        val actions = mutableListOf<String>()
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme {
                    Box(Modifier.width(width.value)) {
                        LogsScreenContent(
                            state = LogsUiState(),
                            onBack = {}, onClear = {}, onCopyAll = { "" }, onCopyFiltered = { "" },
                            onCreateFilteredFile = { _, _ -> }, onTagFilter = {}, onLevelFilter = actions::add,
                        )
                    }
                }
            }
        }
        for (size in listOf(320.dp, 340.dp, 460.dp)) {
            for (font in listOf(1f, 1.5f, 2f)) {
                rule.runOnIdle {
                    width.value = size
                    scale.value = font
                }
                listOf("Логи", "Копировать", "0 / 0 строк").forEach { text ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    rule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    val result = layouts.single()
                    assertEquals("$text at $size ×$font", 1, result.lineCount)
                    assertTrue(!result.isLineEllipsized(0))
                }
                listOf(
                    LogsScreenTestTags.BACK, LogsScreenTestTags.COPY_MENU, LogsScreenTestTags.SHARE_MENU,
                    LogsScreenTestTags.CLEAR_TOP, LogsScreenTestTags.EXPORT_FOOTER, LogsScreenTestTags.CLEAR_FOOTER,
                ).forEach { rule.onNodeWithTag(it).assertIsDisplayed() }
                val bounds = listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR").map { level ->
                    val chip = rule.onNodeWithTag(LogsScreenTestTags.filterChip(level)).assertIsDisplayed()
                    chip.performClick()
                    rule.runOnIdle { assertEquals(level, actions.last()) }
                    chip.getUnclippedBoundsInRoot()
                }
                assertTrue("$size ×$font $bounds", bounds.all { it.left >= 12.dp && it.right <= size - 12.dp })
                bounds.zipWithNext().forEach { (a, b) -> assertTrue(a.right <= b.left || a.bottom < b.top) }
                if (size == 460.dp && font == 1f) assertEquals(bounds.first().top, bounds.last().top)
            }
        }
    }
}
