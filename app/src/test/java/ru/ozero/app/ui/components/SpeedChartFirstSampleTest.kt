package ru.ozero.app.ui.components

import androidx.compose.ui.graphics.Path
import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import org.junit.Test

class SpeedChartFirstSampleTest {
    @Test
    fun emptyHistoryDoesNotMutatePathAndSinglePointOnlyPositionsTheCursor() {
        val path = mockk<Path>(relaxed = true)
        path.addPolyline(emptyList(), step = 8f, height = 120f, safeMax = 100f)
        verify { path wasNot Called }
        path.addPolyline(listOf(25f), step = 8f, height = 120f, safeMax = 100f)
        verifySequence { path.moveTo(0f, 90f) }
    }

    @Test
    fun firstLivePointAfterRestorePreservesThePeakAndReturnsToBaseline() {
        val path = mockk<Path>(relaxed = true)
        path.addPolyline(listOf(25f, 100f, 0f), step = 8f, height = 120f, safeMax = 100f)
        verifySequence {
            path.moveTo(0f, 90f)
            path.lineTo(8f, 0f)
            path.lineTo(16f, 120f)
        }
    }
}
