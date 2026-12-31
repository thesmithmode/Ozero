package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopTrafficTimeframesTest {
    @Test
    fun `high speed chart labels stay on one line at normal and double scale`() = runComposeUiTest {
        val scale = mutableStateOf(1f)
        val traffic = DesktopLiveTraffic(
            hasTrafficSample = true,
            samples = listOf(DesktopSpeedSample(1_000, 500f * 1024 * 1024, 0f)),
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroDesktopTheme {
                    Box(Modifier.width(340.dp).padding(horizontal = 16.dp)) {
                        DesktopLiveTrafficCard(traffic, compact = true)
                    }
                }
            }
        }
        for (font in listOf(1f, 2f)) {
            scale.value = font
            val zero = onNodeWithText("0").getUnclippedBoundsInRoot()
            val start = onNodeWithText("-1m").getUnclippedBoundsInRoot()
            assertTrue(start.top >= zero.bottom + 4.dp)
            for (text in listOf("500.0 MB/s", "250.0 MB/s", "-1m", "-30s", "now")) {
                val layouts = mutableListOf<TextLayoutResult>()
                onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertEquals(1, layout.lineCount, "$text at $font")
                assertTrue(!layout.didOverflowHeight && !layout.isLineEllipsized(0), "$text at $font")
                val left = layout.getLineLeft(0)
                val right = layout.getLineRight(0)
                assertTrue(
                    left >= 0f && right <= layout.size.width,
                    "$text at $font: line=$left..$right size=${layout.size} ${layout.layoutInput.constraints}",
                )
            }
        }
    }

    @Test
    fun `a mouse wheel reveals the full last period at double font size`() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                OzeroDesktopTheme {
                    Box(Modifier.width(320.dp).padding(horizontal = 16.dp)) {
                        DesktopLiveTrafficCard(DesktopLiveTraffic(hasTrafficSample = true), compact = true)
                    }
                }
            }
        }
        val row = onNodeWithTag("desktop_traffic_periods")
        val end = row.getUnclippedBoundsInRoot().right
        val last = onNodeWithText("1ч")
        assertTrue(last.getUnclippedBoundsInRoot().right > end)
        row.performMouseInput {
            moveTo(center)
            repeat(3) { scroll(1f) }
        }
        assertTrue(last.getUnclippedBoundsInRoot().right <= end)
        last.performClick().assertIsSelected()
    }

    @Test
    fun `four periods stay in one ordered row and remain selectable on narrow windows`() = runComposeUiTest {
        val width = mutableStateOf(320.dp)
        val scale = mutableStateOf(1f)
        val traffic = DesktopLiveTraffic(hasTrafficSample = true, rxBytes = 1_048_576, txBytes = 2_048)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroDesktopTheme {
                    Box(Modifier.width(width.value).padding(horizontal = 16.dp)) {
                        DesktopLiveTrafficCard(traffic, compact = width.value < 360.dp || scale.value > 1f)
                    }
                }
            }
        }
        val periods = listOf("1м", "5м", "30м", "1ч").map { onNodeWithText(it) }
        for (size in listOf(320.dp, 340.dp, 460.dp)) {
            for (font in listOf(1f, 1.5f, 2f)) {
                width.value = size
                scale.value = font
                val bounds = periods.map { it.getUnclippedBoundsInRoot() }
                val context = "width=$size font=$font bounds=$bounds"
                if (font == 1f) {
                    val row = onNodeWithTag("desktop_traffic_periods").getUnclippedBoundsInRoot()
                    assertTrue(bounds.first().left >= row.left && bounds.last().right <= row.right, context)
                }
                val chart = onNodeWithTag("desktop_traffic_chart").getUnclippedBoundsInRoot()
                val uptime = onNodeWithText("Время: 00:00").getUnclippedBoundsInRoot()
                assertTrue(chart.top >= uptime.bottom + 4.dp, context)
                assertTrue(bounds.first().top >= chart.bottom + 4.dp, context)
                if (size < 360.dp || font > 1f) {
                    val speed = onNodeWithText("↓ 0 B/s  ↑ 0 B/s").getUnclippedBoundsInRoot()
                    assertTrue(uptime.top >= speed.bottom, context)
                    assertEquals(chart.right, uptime.right, context)
                    val total = onNodeWithText("↓ 1.0 MB").getUnclippedBoundsInRoot()
                    assertTrue(total.top >= bounds.first().bottom + 4.dp, context)
                }
                bounds.zipWithNext().forEach { (first, second) ->
                    assertEquals(first.top, second.top, context)
                    assertEquals(first.bottom, second.bottom, context)
                    assertTrue(first.right < second.left, context)
                }
                periods.forEach { period ->
                    period.performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
                }
                onNodeWithText("↓ 1.0 MB").assertIsDisplayed()
                onNodeWithText("↑ 2.0 KB").assertIsDisplayed()
            }
        }
    }
}
