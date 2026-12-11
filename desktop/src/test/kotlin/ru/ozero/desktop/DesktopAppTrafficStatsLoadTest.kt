package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG
import ru.ozero.desktop.settings.DesktopTrafficStatsStore

@OptIn(ExperimentalTestApi::class)
class DesktopAppTrafficStatsLoadTest {
    @TempDir
    lateinit var home: Path

    private var originalHome: String? = null

    @BeforeEach
    fun isolateUserHome() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it must be unset for an isolated app test")
        }
        originalHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
    }

    @AfterEach
    fun restoreUserHome() {
        originalHome?.let { System.setProperty("user.home", it) }
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `app reports an unreadable traffic history then loads after file repair and restart`() {
        val historyFile = DesktopPaths.current.trafficHistory()
        Files.createDirectories(historyFile.parent)
        Files.writeString(historyFile, "{ not valid traffic history")

        val brokenHistoryStore = DesktopTrafficStatsStore(file = historyFile)
        DesktopAppTestFixture(home, trafficStatsStore = brokenHistoryStore).use { fixture ->
            runComposeUiTest {
                val statsScroll = LazyListState()
                openTrafficStats(fixture, statsScroll)
                scrollToNode("Не удалось загрузить историю статистики.")
                onNodeWithText("Не удалось загрузить историю статистики.").assertIsDisplayed()
            }
        }

        Files.delete(historyFile)
        DesktopAppTestFixture(
            home,
            trafficStatsStore = DesktopTrafficStatsStore(file = historyFile),
        ).use { fixture ->
            runComposeUiTest {
                val statsScroll = LazyListState()
                openTrafficStats(fixture, statsScroll)
                scrollToNode("Нет сохранённых завершённых сессий")
                onNodeWithText("Нет сохранённых завершённых сессий", substring = true).assertIsDisplayed()
                assertEquals(
                    0,
                    onAllNodesWithText("Не удалось загрузить историю статистики.").fetchSemanticsNodes().size,
                )
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.openTrafficStats(
        fixture: DesktopAppTestFixture,
        statsScroll: LazyListState,
    ) {
        mainClock.autoAdvance = false
        fixture.navigationState.openHomeDestination(SettingsDestination.TrafficStats)
        setContent {
            fixture.Content(
                trafficStatsListState = statsScroll,
            )
        }
        settle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.scrollToNode(text: String) {
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            .performScrollToNode(hasText(text, substring = true))
        waitForIdle()
    }

}
