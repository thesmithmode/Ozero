package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppUrnetworkTermsPersistenceTest {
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
    fun `network selection persists without an extra dialog`() {
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(DesktopUserPreferences())
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                setContent { fixture.Content(settingsScrollState = settingsScroll) }
                settle()
                openUrnetworkSettings(settingsScroll)
                onNodeWithText("URnetwork").assertIsDisplayed()
                onNodeWithText("В любой сети").assertIsDisplayed()
                onNodeWithText("В любой сети").performSemanticsAction(SemanticsActions.OnClick)
                settle()
                assertEquals(0, onAllNodesWithText("Условия URnetwork").fetchSemanticsNodes().size)
                assertEquals(
                    ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork.ALL,
                    preferencesStore.load().urNetworkProvideNetwork,
                )
                onNodeWithTag("urnetwork_back").performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithTag("urnetwork_settings").assertDoesNotExist()
                scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.URNETWORK)
                onNodeWithTag(DesktopSettingsNavTestTags.URNETWORK).assertIsDisplayed()
            }
        }
    }

    private fun ComposeUiTest.openUrnetworkSettings(settingsScroll: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.URNETWORK)
        onNodeWithTag(DesktopSettingsNavTestTags.URNETWORK).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
