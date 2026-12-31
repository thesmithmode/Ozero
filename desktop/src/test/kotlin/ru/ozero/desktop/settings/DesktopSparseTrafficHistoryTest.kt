package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopSparseTrafficHistoryTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `all history keeps totals for recent sessions sharing one bucket`() {
        val month = DesktopTrafficTimeframe.ALL.bucketMs
        val start = 680 * month
        val file = root.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        val first = store.startSession("WARP", startedAt = start + 1_000)
        store.updateTraffic(first, 500, 200)
        store.finishSession(first, endedAt = start + 2_000)
        val second = store.startSession("SINGBOX", startedAt = start + month - 4_000)
        store.updateTraffic(second, 20, 80)
        store.finishSession(second, endedAt = start + month - 2_000)

        val rows = DesktopTrafficStatsStore(file).load()
        val stats = DesktopTrafficStatsModel.build(rows, DesktopTrafficTimeframe.ALL, nowMs = start + month)
        assertEquals(setOf(first, second), stats.sessions.map { it.id }.toSet())
        assertEquals(520L, stats.totalRxBytes)
        assertEquals(280L, stats.totalTxBytes)
        assertEquals(listOf(start, start + month), stats.chartBuckets)
        assertEquals(listOf(800L, 0L), stats.chartLines.getValue(DesktopTrafficStatsModel.ALL_ENGINES))
        assertEquals(listOf(700L, 0L), stats.chartLines.getValue("WARP"))
        assertEquals(listOf(100L, 0L), stats.chartLines.getValue("SINGBOX"))
    }

    @Test
    fun `the all history screen already displays a chart for the first completed session`() = runComposeUiTest {
        val now = System.currentTimeMillis()
        val file = root.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        val id = store.startSession("WARP", startedAt = now - 120_000)
        store.updateTraffic(id, 3_072, 1_024)
        store.finishSession(id, endedAt = now - 60_000)
        val rows = DesktopTrafficStatsStore(file).load()
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(900.dp, 1600.dp)) {
                    DesktopTrafficStatsScreen(sessions = rows)
                }
            }
        }

        onNodeWithTag("traffic_chart_plot").assertExists()
        onNodeWithText("Всё").performClick()
        onNodeWithTag("traffic_chart_plot").assertExists()
        onNodeWithTag("traffic_chart_x_axis").assertExists()
        onNodeWithText("3.0 KB", substring = true).assertExists()
    }
}
