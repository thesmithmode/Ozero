package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Path
import java.util.Locale
import java.util.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG
import ru.ozero.desktop.settings.DesktopTrafficStatsStore

@OptIn(ExperimentalTestApi::class)
class TrafficHistoryPairScreenshotTest {
    @TempDir lateinit var home: Path
    private var oldLocale: Locale = Locale.getDefault()
    private var oldTimeZone: TimeZone = TimeZone.getDefault()
    private var oldHome: String? = null

    @BeforeEach fun setLocale() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it must be unset for an isolated app test")
        }
        oldHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        oldLocale = Locale.getDefault()
        oldTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ru-RU"))
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @AfterEach fun cleanup() {
        Locale.setDefault(oldLocale)
        TimeZone.setDefault(oldTimeZone)
        oldHome?.let { System.setProperty("user.home", it) }
    }

    @Test fun allHistoryUsesTheRealRouteAndShowsThePreparedSessions() {
        val store = DesktopTrafficStatsStore(home.resolve("traffic.json"))
        val rows = trafficPairRows()
        rows.forEach { row ->
            val start = row[1].toLong()
            val id = store.startSession(row[0], startedAt = start)
            store.updateTraffic(id, row[2].toLong(), row[3].toLong())
            store.finishSession(id, endedAt = start + 60_000)
        }
        assertEquals(3072L, store.load().sumOf { it.rxBytes ?: 0L })
        assertEquals(1536L, store.load().sumOf { it.txBytes ?: 0L })
        assertEquals(setOf("WARP", "OPERA"), store.load().map { it.engineId }.toSet())
        DesktopAppTestFixture(home, trafficStatsStore = store).use { fixture ->
            fixture.navigationState.openHomeDestination(SettingsDestination.TrafficStats)
            runDesktopComposeUiTest(width = 360, height = 800) {
                mainClock.autoAdvance = false
                setContent {
                    fixture.Content(viewport = Modifier.size(360.dp, 800.dp).testTag("pair_viewport"))
                }
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNodeWithTag("traffic_stats").assertIsDisplayed()
                onNodeWithText("Статистика трафика").assertIsDisplayed()
                onNodeWithText("0 сессий").assertIsDisplayed()
                onNodeWithTag("tf_all").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    mainClock.advanceTimeByFrame()
                    onAllNodesWithText("2 сессий").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("2 сессий").assertIsDisplayed()
                onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
                    .performScrollToNode(hasTestTag("traffic_chart"))
                onNodeWithTag("traffic_chart").assertIsDisplayed()
                onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
                    .performScrollToNode(hasTestTag("tf_all"))
                saveComparisonScreenshot(
                    onNodeWithTag("pair_viewport"),
                    "traffic-route-history-all-360.png",
                    expectedSize = IntSize(360, 800),
                )
                onNodeWithTag("traffic_stats_back").assertIsDisplayed().performClick()
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNodeWithTag("traffic_stats").assertDoesNotExist()
            }
        }
    }

    private fun trafficPairRows(): List<List<String>> {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "scripts/coverage/traffic-history-fixture.csv").isFile }
        return File(root, "scripts/coverage/traffic-history-fixture.csv").readLines().map { it.split(',') }
    }
}
