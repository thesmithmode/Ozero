package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertTrue
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopLiveTrafficCardTest {
    @Test
    fun `card reports unavailable counters instead of idle zeros`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(900.dp, 300.dp)) {
                OzeroDesktopTheme { DesktopLiveTrafficCard(DesktopLiveTraffic.EMPTY) }
            }
        }
        assertTrue(onAllNodesWithText("Счётчики трафика недоступны").fetchSemanticsNodes().isNotEmpty())
        assertTrue(onAllNodesWithText("↓ 0 B/s  ↑ 0 B/s").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("↓ 0 B").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("↑ 0 B").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("Время: 00:00").fetchSemanticsNodes().isEmpty())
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
