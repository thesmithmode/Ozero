package ru.ozero.desktop.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class DesktopLiveTrafficCardTest {
    @Test
    fun `idle card shows zero speed uptime timeframes and totals like Android`() = runComposeUiTest {
        setContent { DesktopLiveTrafficCard(DesktopLiveTraffic.EMPTY) }
        onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertIsDisplayed()
        onNodeWithText("Время: 00:00").assertIsDisplayed()
        onNodeWithText("↓ 0 B").assertIsDisplayed()
        onNodeWithText("↑ 0 B").assertIsDisplayed()
        listOf("1м", "5м", "30м", "1ч").forEach { onNodeWithText(it).assertIsDisplayed() }
        onNodeWithText("5м").performClick()
        onNodeWithText("-5m").assertIsDisplayed()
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
        )
        setContent { DesktopLiveTrafficCard(traffic) }
        onNodeWithText("↓ 4.0 KB/s  ↑ 512 B/s").assertIsDisplayed()
        onNodeWithText("↓ 1.0 MB").assertIsDisplayed()
        onNodeWithText("↑ 2.0 KB").assertIsDisplayed()
    }
}
