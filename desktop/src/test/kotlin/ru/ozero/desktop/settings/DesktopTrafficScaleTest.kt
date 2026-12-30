package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.chartNiceMax
import ru.ozero.commonvpn.BytesFormatter

class DesktopTrafficScaleTest {
    @Test
    fun `large text preserves short axes and samples endpoints and midpoint of crowded axes`() {
        val labels = listOf("A", "B", "C", "D", "E")
        assertEquals(labels, visibleChartLabels(labels, false))
        assertEquals(labels.take(3), visibleChartLabels(labels.take(3), true))
        assertEquals(listOf("A", "C", "E"), visibleChartLabels(labels, true))
        assertEquals(listOf("A", "B", "D"), visibleChartLabels(labels.take(4), true))
    }

    @Test
    fun `empty axes stay empty and maxima use Android chart scaling`() {
        DesktopTrafficTimeframe.entries.forEach {
            assertEquals(emptyList<String>(), chartLabels(emptyList(), it))
        }
        assertEquals(10_240f, chartNiceMax(-1f))
        assertEquals(10_240f, chartNiceMax(0f))
        assertEquals(10f * 1.05f, chartNiceMax(10f))
        assertEquals(10.1f * 1.05f, chartNiceMax(10.1f))
        assertEquals(20.1f * 1.05f, chartNiceMax(20.1f))
        assertEquals(50.1f * 1.05f, chartNiceMax(50.1f))
    }

    @Test
    fun `byte units change at binary boundaries and stay in TB for large counters`() {
        assertEquals("1023 B", BytesFormatter.humanReadable(1023))
        listOf("KB", "MB", "GB", "TB", "TB").forEachIndexed { index, unit ->
            val power = 1L shl (10 * (index + 1))
            val amount = if (index == 4) 1024 else 1
            assertEquals("$amount.0 $unit", BytesFormatter.humanReadable(power))
            assertEquals("${amount * 1.5} $unit", BytesFormatter.humanReadable(power + power / 2))
        }
        assertEquals("8388608.0 TB", BytesFormatter.humanReadable(Long.MAX_VALUE))
    }
}
