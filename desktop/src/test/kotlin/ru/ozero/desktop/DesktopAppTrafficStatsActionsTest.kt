package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopTrafficStatsStore

@OptIn(ExperimentalTestApi::class)
class DesktopAppTrafficStatsActionsTest {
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
    fun `app deletes and clears persisted traffic history from statistics destination`() {
        val store = DesktopTrafficStatsStore()
        val now = System.currentTimeMillis()
        val clearableId = store.startSession("BYEDPI", startedAt = now - 2 * 60 * 60 * 1000L)
        store.finishSession(clearableId, endedAt = now - 60 * 60 * 1000L)
        val deletableId = store.startSession("WARP", startedAt = now - 30 * 60 * 1000L)
        store.finishSession(deletableId, endedAt = now - 29 * 60 * 1000L)

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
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

                onNodeWithText("2 сессий").assertIsDisplayed()
                scrollTo("История сессий")
                onNodeWithText("История сессий", substring = true).performClick()
                settle()
                onAllNodesWithText("×")[0].performClick()
                awaitText("1 сессий")
                org.junit.jupiter.api.Assertions.assertEquals(
                    listOf(clearableId),
                    DesktopTrafficStatsStore().load().map { it.id },
                )

                scrollTo("История сессий")
                onNodeWithText("Очистить").performClick()
                settle()
                onNodeWithText("Очистить историю сессий?").assertIsDisplayed()
                onAllNodesWithText("Очистить")[1].performClick()
                awaitText("Нет сохранённых завершённых сессий")
            }
        }

        org.junit.jupiter.api.Assertions.assertTrue(DesktopTrafficStatsStore().load().isEmpty())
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

    private fun androidx.compose.ui.test.ComposeUiTest.awaitText(text: String) {
        val previousAutoAdvance = mainClock.autoAdvance
        mainClock.autoAdvance = true
        try {
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            mainClock.autoAdvance = previousAutoAdvance
        }
    }
}
