package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.components.TrafficTimeframe
import ru.ozero.desktop.OzeroDesktopTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopLiveTrafficCardTest {
    @Test
    fun `unavailable counters keep all periods on one line at 360dp without stale values`() = runComposeUiTest {
        val traffic = mutableStateOf(
            DesktopLiveTraffic(
                rxBps = 4_096.0,
                rxBytes = 1_048_576,
                sessionStartMs = 1_000L,
                samples = listOf(DesktopSpeedSample(1_000L, 4_096f, 512f)),
            ),
        )
        setContent {
            Box(Modifier.size(360.dp, 640.dp)) {
                OzeroDesktopTheme { DesktopLiveTrafficCard(traffic.value, compact = true) }
            }
        }
        val periods = TrafficTimeframe.entries.map { onNodeWithText(DesktopStrings.get(it.labelKey, "ru")) }
        val bounds = periods.map { it.getUnclippedBoundsInRoot() }
        assertEquals(4, bounds.size)
        bounds.zipWithNext().forEach { (left, right) ->
            assertEquals(left.top, right.top)
            assertTrue(left.right < right.left)
        }
        onNodeWithTag("desktop_traffic_chart").assertExists()
        onNodeWithText("Счётчики трафика недоступны").assertDoesNotExist()
        onNodeWithText("↓ 4.0 KB/s  ↑ 0 B/s").assertDoesNotExist()
        onNodeWithText("↓ 1.0 MB").assertDoesNotExist()
        onNodeWithText("Время: 00:00").assertDoesNotExist()
        periods.last().performClick().assertIsSelected()
        runOnIdle {
            traffic.value = traffic.value.copy(hasTrafficSample = true, hasSpeedSample = true, sessionStartMs = 0L)
        }
        onNodeWithText("Счётчики трафика недоступны").assertDoesNotExist()
        onNodeWithText("↓ 4.0 KB/s  ↑ 0 B/s").assertExists()
        onNodeWithText("↓ 1.0 MB").assertExists()
        periods.last().assertIsSelected()
        runOnIdle { traffic.value = traffic.value.copy(hasTrafficSample = false) }
        onNodeWithText("Счётчики трафика недоступны").assertDoesNotExist()
        onNodeWithText("↓ 4.0 KB/s  ↑ 0 B/s").assertDoesNotExist()
        onNodeWithText("↓ 1.0 MB").assertDoesNotExist()
        periods.last().assertIsSelected()
    }

    @Test
    fun `all chart periods stay on one line on narrow screens`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(320.dp, 400.dp)) {
                OzeroDesktopTheme {
                    DesktopLiveTrafficCard(DesktopLiveTraffic.EMPTY, compact = true, showIdleChart = true)
                }
            }
        }
        val periods = TrafficTimeframe.entries.map { onNodeWithText(DesktopStrings.get(it.labelKey, "ru")) }
        val bounds = periods.map { it.fetchSemanticsNode().boundsInRoot }
        assertEquals(4, bounds.size)
        bounds.zipWithNext().forEach { (left, right) ->
            assertEquals(left.center.y, right.center.y)
            assertTrue(left.right < right.left)
        }
        periods.forEach { it.performScrollTo().performClick().assertIsSelected() }
    }

    @Test
    fun `card reports unavailable counters instead of idle zeros`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(900.dp, 300.dp)) {
                OzeroDesktopTheme { DesktopLiveTrafficCard(DesktopLiveTraffic.EMPTY) }
            }
        }
        assertTrue(onAllNodesWithText("—").fetchSemanticsNodes().isNotEmpty())
        assertTrue(onAllNodesWithText("↓ 0 B/s  ↑ 0 B/s").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("↓ 0 B").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("↑ 0 B").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("Время: 00:00").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `idle chart retains zero speeds and totals`() = runComposeUiTest {
        setContent { OzeroDesktopTheme { DesktopLiveTrafficCard(DesktopLiveTraffic.EMPTY, showIdleChart = true) } }
        onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertExists()
        onNodeWithText("↓ 0 B").assertExists()
        onNodeWithText("↑ 0 B").assertExists()
        assertTrue(onAllNodesWithText("—").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `baseline shows totals and time while speed and axis await a delta`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val history = DesktopSpeedHistory()
        val now = System.currentTimeMillis() - 3_600_000L
        val traffic = mutableStateOf(history.recordLive(now, 1_048_576, 2_048))
        setContent {
            Box(Modifier.size(900.dp, 300.dp)) {
                OzeroDesktopTheme { DesktopLiveTrafficCard(traffic.value) }
            }
        }
        mainClock.advanceTimeBy(1_100)
        onNodeWithText("↓ —  ↑ —").assertExists()
        onNodeWithText("↓ 1.0 MB").assertExists()
        onNodeWithText("↑ 2.0 KB").assertExists()
        onNodeWithText("Время: 1:", substring = true).assertExists()
        assertEquals(3, onAllNodesWithText("—").fetchSemanticsNodes().size)
        runOnIdle { traffic.value = history.recordLive(now + 1_000, 1_048_576, 2_048) }
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertExists()
        assertTrue(onAllNodesWithText("—").fetchSemanticsNodes().isEmpty())
        runOnIdle { traffic.value = history.recordLive(now + 2_000, 100, 50) }
        mainClock.advanceTimeBy(1_100)
        onNodeWithText("↓ —  ↑ —").assertExists()
        onNodeWithText("↓ 100 B").assertExists()
        assertEquals(3, onAllNodesWithText("—").fetchSemanticsNodes().size)
    }

    @Test
    fun `session timer resets when the active tunnel returns to the idle chart`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val traffic = mutableStateOf(
            DesktopLiveTraffic(sessionStartMs = System.currentTimeMillis() - 3_600_000L, hasTrafficSample = true),
        )
        setContent {
            OzeroDesktopTheme { DesktopLiveTrafficCard(traffic.value, showIdleChart = true) }
        }
        mainClock.advanceTimeBy(1_100)
        onNodeWithText("Время: 1:", substring = true).assertExists()
        runOnIdle { traffic.value = DesktopLiveTraffic.EMPTY }
        mainClock.advanceTimeBy(1_100)
        onNodeWithText("Время: 00:00").assertExists()
    }

    @Test
    fun `live traffic renders speed and totals`() = runComposeUiTest {
        val traffic = DesktopLiveTraffic(
            samples = listOf(DesktopSpeedSample(1_000, 2_048f, 1_024f), DesktopSpeedSample(2_000, 4_096f, 512f)),
            rxBps = 4_096.0,
            txBps = 512.0,
            rxBytes = 1_048_576,
            txBytes = 2_048,
            sessionStartMs = 0L,
            hasTrafficSample = true,
        )
        setContent {
            Box(Modifier.size(900.dp, 300.dp)) {
                OzeroDesktopTheme { DesktopLiveTrafficCard(traffic) }
            }
        }
        assertTrue(onAllNodesWithText("↓ 4.0 KB/s  ↑ 512 B/s").fetchSemanticsNodes().isNotEmpty())
        assertTrue(onAllNodesWithText("↓ 1.0 MB").fetchSemanticsNodes().isNotEmpty())
        assertTrue(onAllNodesWithText("↑ 2.0 KB").fetchSemanticsNodes().isNotEmpty())
    }
}
