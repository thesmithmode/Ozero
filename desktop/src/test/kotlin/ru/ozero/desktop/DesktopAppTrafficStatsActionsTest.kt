package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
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
import ru.ozero.desktop.settings.DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG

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

        DesktopAppTestFixture(home, trafficStatsStore = store).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val statsScroll = LazyListState()
                fixture.navigationState.openHomeDestination(SettingsDestination.TrafficStats)
                setContent {
                    fixture.Content(
                        trafficStatsListState = statsScroll,
                    )
                }
                settle()

                scrollToNode("2 сессий")
                onNodeWithText("2 сессий").assertIsDisplayed()
                scrollToNode("История сессий")
                onNodeWithText("История сессий", substring = true)
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                scrollToTag("desktop-traffic-session-delete-$deletableId")
                onNodeWithTag("desktop-traffic-session-delete-$deletableId")
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                org.junit.jupiter.api.Assertions.assertEquals(
                    listOf(clearableId),
                    store.load().map { it.id },
                )
                settle()
                scrollToNode("1 сессий")
                onNodeWithText("1 сессий").assertIsDisplayed()

                scrollToNode("История сессий")
                onNodeWithText("Очистить").performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithText("Очистить историю сессий?").assertIsDisplayed()
                onAllNodesWithText("Очистить")[1].performSemanticsAction(SemanticsActions.OnClick)
                settle()
                scrollToNode("Нет сохранённых завершённых сессий")
                awaitText("Нет сохранённых завершённых сессий")
            }
        }

        org.junit.jupiter.api.Assertions.assertTrue(store.load().isEmpty())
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

    private fun androidx.compose.ui.test.ComposeUiTest.scrollToTag(tag: String) {
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasTestTag(tag))
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.awaitText(text: String) {
        settle()
        onNodeWithText(text, substring = true).assertIsDisplayed()
    }
}
