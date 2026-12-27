package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.assertArrayEquals
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppBackupFailureTest {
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
    fun `backup export explains an unreadable subscription store without rewriting it`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val subscriptionFile = DesktopSubscriptionStore.defaultDesktopSubscriptionFile()
        Files.createDirectories(subscriptionFile.parent)
        val malformed = "{malformed subscription store".toByteArray()
        Files.write(subscriptionFile, malformed)

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                setContent { fixture.Content(settingsScrollState = settingsScroll) }
                settle()
                onAllNodesWithText("Настройки").filterToOne(hasClickAction())
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                scrollToEnd(settingsScroll)
                onAllNodesWithText("Экспорт / Импорт").filterToOne(hasClickAction())
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()

                val exportButton = onNodeWithText("Экспортировать настройки")
                exportButton.assertIsDisplayed()
                exportButton.performClick()
                settle()
                onNodeWithText("Продолжить").performClick()
                settle()
                onNodeWithText("Не удалось прочитать подписки, поэтому резервная копия не создана.")
                    .assertIsDisplayed()
            }
        }

        assertArrayEquals(malformed, Files.readAllBytes(subscriptionFile))
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.scrollToEnd(scrollState: LazyListState) {
        mainClock.advanceTimeBy(100)
        runOnIdle { scrollState.requestScrollToItem(8) }
        mainClock.advanceTimeBy(100)
    }
}
