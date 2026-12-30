package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopTrafficStatsChartBranchMatrixTest {
    private val hour = 3_600_000L
    private val day = 24L * hour

    private fun session(id: String, engine: String, ageMs: Long, bytes: Long) = DesktopTrafficSession(
        id = id,
        engineId = engine,
        startedAt = System.currentTimeMillis() - ageMs - 60_000L,
        endedAt = System.currentTimeMillis() - ageMs,
        rxBytes = bytes,
        txBytes = 0,
        durationMs = 60_000L,
        status = DesktopSessionStatus.DISCONNECTED,
    )

    @Test
    fun `chart uses Android scale and byte labels for 3072 bytes`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(360.dp, 640.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(sessions = listOf(session("warp", "WARP", hour, 3072)))
                }
            }
        }

        onNodeWithText("3.2 KB").assertExists()
        onNodeWithText("645 B").assertExists()
        onNodeWithText("4.9 KB").assertDoesNotExist()
    }

    @Test
    fun `one missing WARP counter uses the unavailable-counter fallback`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(900.dp, 1600.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = listOf(session("warp", "WARP", hour, 512).copy(txBytes = null)),
                    )
                }
            }
        }

        onNodeWithText("↓ —").assertExists()
        onNodeWithText("↑ —").assertExists()
        onNodeWithTag("traffic_chart").assertDoesNotExist()
        onNodeWithText("Текущий WARP-сеанс").assertDoesNotExist()
        onNodeWithText("↓ 512 B").assertDoesNotExist()
    }

    @Test
    fun `chart scaling follows Android values and single-engine legend`() = runComposeUiTest {
        val sessions = listOf(
            session("warp", "WARP", day + hour, 100),
            session("byedpi", "BYEDPI", 2 * day + hour, 150),
            session("singbox", "SINGBOX", 3 * day + hour, 300),
            session("fptn", "FPTN", 4 * day + hour, 800),
        )
        setContent {
            Box(Modifier.size(900.dp, 3800.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(sessions = sessions)
                }
            }
        }

        onNodeWithTag("traffic_chart_y_axis").assertExists()
        onNodeWithTag("traffic_chart_plot").assertExists()
        onNodeWithTag("traffic_chart_x_axis").assertExists()
        onNodeWithText("840 B").assertExists()
        onNodeWithText("Все").assertExists()

        onNode(hasText("WARP") and hasClickAction()).performClick()
        onNodeWithText("105 B").assertExists()
        onNodeWithText("Все").assertDoesNotExist() // one engine line hides the all-engines legend

        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNodeWithText("158 B").assertExists()

        onNode(hasText("SINGBOX") and hasClickAction()).performClick()
        onNodeWithText("315 B").assertExists()

        onNode(hasText("FPTN") and hasClickAction()).performClick()
        onNodeWithText("840 B").assertExists()
        onNodeWithText("Сбросить фильтры").performClick()
        onNodeWithText("Все").assertExists()
    }

    @Test
    fun `all timeframe chart renders the short bucket-label path`() = runComposeUiTest {
        val now = System.currentTimeMillis()
        val sessions = listOf(
            session("old", "WARP", 92 * day, 1024),
            session("middle", "BYEDPI", 62 * day, 2048),
            session("recent", "SINGBOX", 32 * day, 4096),
        )
        val buckets = DesktopTrafficStatsModel.buildChart(
            sessions,
            DesktopTrafficTimeframe.ALL,
            now,
        ).first
        check(buckets.size in 2..5) { "Expected a short chart label path; buckets=${buckets.size}" }
        val firstLabel = SimpleDateFormat("MM.yy", Locale.getDefault()).format(Date(buckets.first()))

        setContent {
            Box(Modifier.size(900.dp, 3800.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(sessions = sessions)
                }
            }
        }

        onNodeWithText("Всё").performClick()
        onNodeWithText(firstLabel).assertExists()
    }
}
