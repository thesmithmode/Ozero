package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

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
    fun `empty axes stay empty and positive maxima round up on the decimal scale`() {
        DesktopTrafficTimeframe.entries.forEach {
            assertEquals(emptyList<String>(), chartLabels(emptyList(), it))
        }
        assertEquals(0.0, niceMaximum(-1.0))
        assertEquals(0.0, niceMaximum(0.0))
        assertEquals(10.0, niceMaximum(10.0))
        assertEquals(20.0, niceMaximum(10.1))
        assertEquals(50.0, niceMaximum(20.1))
        assertEquals(100.0, niceMaximum(50.1))
    }

    @Test
    fun `byte units change at binary boundaries and stay in PiB for large counters`() {
        assertEquals("1023 B", formatTrafficBytes(1023))
        listOf("KiB", "MiB", "GiB", "TiB", "PiB").forEachIndexed { index, unit ->
            val power = 1L shl (10 * (index + 1))
            assertEquals("1.0 $unit", formatTrafficBytes(power))
            assertEquals("1.5 $unit", formatTrafficBytes(power + power / 2))
        }
        assertEquals("8192.0 PiB", formatTrafficBytes(Long.MAX_VALUE))
    }
}
