package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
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
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore

@OptIn(ExperimentalTestApi::class)
class DesktopAppLogNavigationTest {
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
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `logs destination refreshes startup event and clears it only after confirmation`() {
        val routingPolicyStore = DesktopRoutingPolicyStore()
        val logStore = DesktopLogStore(home.resolve("logs/desktop.log"))
        DesktopAppTestFixture(home, routingPolicyStore, logStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNode(hasText("Настройки") and hasClickAction()).performClick()
                mainClock.advanceTimeBy(600)
                onNodeWithTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER).performScrollToNode(hasText("Логи"))
                onAllNodesWithText("Логи").filterToOne(hasClickAction() and !isSelectable())
                    .performSemanticsAction(SemanticsActions.OnClick)
                mainClock.advanceTimeBy(600)
                waitForIdle()
                onNodeWithText("Desktop запущен", substring = true).assertIsDisplayed()

                onNodeWithText("Очистить").performClick()
                onNodeWithText("Очистить журнал?").assertIsDisplayed()
                onNodeWithText("Отмена").performClick()
                mainClock.advanceTimeBy(600)
                onNodeWithText("Desktop запущен", substring = true).assertIsDisplayed()

                onNodeWithText("Очистить").performClick()
                onNodeWithText("Очистить журнал").performClick()
                awaitText("Нет событий для выбранных фильтров.")
                onNodeWithText("Нет событий для выбранных фильтров.").assertIsDisplayed()
                assertTrue(logStore.readRecent().isEmpty())
            }
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `logs clear failure is shown and refresh recovers after the file path is repaired`() {
        val logFile = home.resolve("logs/desktop.log")
        val logStore = DesktopLogStore(logFile)
        logStore.append(DesktopLogStore.Level.INFO, "Fixture", "seed event")

        DesktopAppTestFixture(home, DesktopRoutingPolicyStore(), logStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                onNode(hasText("Настройки") and hasClickAction()).performClick()
                settle()
                onNodeWithTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER).performScrollToNode(hasText("Логи"))
                onAllNodesWithText("Логи").filterToOne(hasClickAction() and !isSelectable())
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithText("Desktop запущен", substring = true).assertIsDisplayed()

                Files.delete(logFile)
                Files.createDirectory(logFile)
                onNodeWithText("Очистить").performClick()
                onNodeWithText("Очистить журнал").performClick()
                awaitText("Не удалось очистить журнал на этом устройстве.")
                onNodeWithText("Не удалось очистить журнал на этом устройстве.").assertIsDisplayed()

                Files.delete(logFile)
                logStore.append(DesktopLogStore.Level.INFO, "Fixture", "recovered event")
                onNodeWithText("Обновить").performClick()
                awaitText("recovered event")
                assertEquals(
                    0,
                    onAllNodesWithText("Не удалось очистить журнал на этом устройстве.")
                        .fetchSemanticsNodes().size,
                )
            }
        }

        assertTrue(logStore.readRecent().any { "recovered event" in it })
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = 10_000) {
            mainClock.advanceTimeByFrame()
            onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
