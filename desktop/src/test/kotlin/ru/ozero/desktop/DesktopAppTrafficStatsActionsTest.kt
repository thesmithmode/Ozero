package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
        val deletableId = store.startSession("WARP", startedAt = 1_000L)
        store.finishSession(deletableId, endedAt = 2_000L)
        val clearableId = store.startSession("BYEDPI", startedAt = 3_000L)
        store.finishSession(clearableId, endedAt = 4_000L)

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
                onAllNodesWithText("×")[0].performClick()
                settle()
                org.junit.jupiter.api.Assertions.assertEquals(
                    listOf(clearableId),
                    DesktopTrafficStatsStore().load().map { it.id },
                )

                onNodeWithText("Очистить").performClick()
                settle()
                onNodeWithText("Очистить историю сессий?").assertIsDisplayed()
                onAllNodesWithText("Очистить")[1].performClick()
                settle()
                onNodeWithText("Нет сохранённых завершённых сессий", substring = true).assertIsDisplayed()
            }
        }

        org.junit.jupiter.api.Assertions.assertTrue(DesktopTrafficStatsStore().load().isEmpty())
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
