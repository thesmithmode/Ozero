package ru.ozero.app.ui.components

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChartScaleBoundaryTest {
    @Test
    fun absentRatesHaveDefaultHeadroomAndInvalidAxesHaveNoLabels() {
        for (rate in listOf(-1f, 0f)) {
            assertEquals(10_240f, chartNiceMax(rate))
            assertTrue(chartAxisLabels(rate, 4).isEmpty())
        }
        for (steps in listOf(-1, 0)) {
            assertTrue(chartAxisLabels(1024f, steps).isEmpty())
        }
        assertEquals(listOf(10_240L, 5_120L, 0L), chartAxisLabels(chartNiceMax(0f), 2))
    }

    @Test
    fun scaleSnapsOnlyWhenTheNextLevelFitsWithinFivePercent() {
        for (unit in listOf(1024f, 1_048_576f, 1_073_741_824f, 1_099_511_627_776f)) {
            assertEquals(2.5f * unit, chartNiceMax(2.4f * unit))
            assertEquals(2.5f * unit, chartNiceMax(2.5f * unit))
            val between = chartNiceMax(2.3f * unit)
            assertTrue(between in (2.414f * unit)..(2.416f * unit))
            val above = chartNiceMax(2.51f * unit)
            assertTrue(above > 2.51f * unit)
            assertTrue(above < 2.64f * unit)
        }
    }
}
