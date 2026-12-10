package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopPaths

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

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                openTrafficStats(fixture)
                scrollTo("Не удалось загрузить историю статистики.")
                assertTrue(
                    onAllNodesWithText("Не удалось загрузить историю статистики.")
                        .fetchSemanticsNodes().isNotEmpty(),
                )
            }
        }

        Files.delete(historyFile)
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                openTrafficStats(fixture)
                scrollTo("Нет сохранённых завершённых сессий")
                assertTrue(
                    onAllNodesWithText("Нет сохранённых завершённых сессий", substring = true)
                        .fetchSemanticsNodes().isNotEmpty(),
                )
                assertEquals(
                    0,
                    onAllNodesWithText("Не удалось загрузить историю статистики.").fetchSemanticsNodes().size,
                )
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.openTrafficStats(fixture: DesktopAppTestFixture) {
        mainClock.autoAdvance = false
        val settingsScroll = ScrollState(0)
        setContent { fixture.Content(settingsScrollState = settingsScroll) }
        settle()
        onNodeWithText("Настройки").performClick()
        settle()
        runOnIdle { settingsScroll.dispatchRawDelta(1200f) }
        settle()
        onNodeWithText("Статистика трафика").performClick()
        settle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.scrollTo(text: String) {
        val previousAutoAdvance = mainClock.autoAdvance
        mainClock.autoAdvance = true
        try {
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text, substring = true))
        } finally {
            mainClock.autoAdvance = previousAutoAdvance
        }
    }
}
