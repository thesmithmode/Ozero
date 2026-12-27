package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopPaths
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
    fun `URnetwork acceptance stays open after save failure and persists on retry`() {
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(DesktopUserPreferences())
        val settingsFile = DesktopPaths.current.preferences()
        val displacedSettingsFile = settingsFile.resolveSibling("${settingsFile.fileName}.saved")

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                setContent { fixture.Content(settingsScrollState = settingsScroll) }
                settle()
                openUrnetworkSettings(settingsScroll)
                onNodeWithText("Условия ещё не подтверждены.").assertIsDisplayed()
                onNodeWithText("Просмотреть и принять").performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithText("Условия URnetwork").assertIsDisplayed()

                Files.move(settingsFile, displacedSettingsFile)
                try {
                    Files.createDirectory(settingsFile)
                    Files.writeString(settingsFile.resolve("blocker"), "prevent replacement")
                    onNodeWithTag("urnetwork_accept_terms").performSemanticsAction(SemanticsActions.OnClick)
                    settle()
                    onNodeWithText("Не удалось сохранить подтверждение условий.").assertIsDisplayed()
                    onNodeWithText("Условия URnetwork").assertIsDisplayed()
                    assertFalse(DesktopPreferencesStore(displacedSettingsFile).load().urNetworkTermsAccepted)

                    Files.delete(settingsFile.resolve("blocker"))
                    Files.delete(settingsFile)
                    Files.move(displacedSettingsFile, settingsFile)
                    onNodeWithTag("urnetwork_accept_terms").performSemanticsAction(SemanticsActions.OnClick)
                    settle()
                    scrollToTerms()
                    onNodeWithText("Условия подтверждены.").assertIsDisplayed()
                    assertEquals(0, onAllNodesWithText("Просмотреть и принять").fetchSemanticsNodes().size)
                    assertTrue(
                        onAllNodesWithText("Не удалось сохранить подтверждение условий.")
                            .fetchSemanticsNodes().isEmpty(),
                    )
                    assertTrue(preferencesStore.load().urNetworkTermsAccepted)
                } finally {
                    if (Files.exists(displacedSettingsFile)) {
                        Files.deleteIfExists(settingsFile.resolve("blocker"))
                        Files.deleteIfExists(settingsFile)
                        Files.move(displacedSettingsFile, settingsFile)
                    }
                }
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val settingsScroll = LazyListState()
                setContent { fixture.Content(settingsScrollState = settingsScroll) }
                settle()
                openUrnetworkSettings(settingsScroll)
                scrollToTerms()
                onNodeWithText("Условия подтверждены.").assertIsDisplayed()
                assertEquals(0, onAllNodesWithText("Просмотреть и принять").fetchSemanticsNodes().size)
                assertTrue(preferencesStore.load().urNetworkTermsAccepted)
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

    private fun ComposeUiTest.scrollToTerms() {
        val list = onNodeWithTag("urnetwork_desktop_settings")
        val indexForKey = list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        val index = runOnIdle { indexForKey("terms") }
        assertTrue(index >= 0, "Missing URnetwork terms card")
        list.performSemanticsAction(SemanticsActions.ScrollToIndex) { scroll -> assertTrue(scroll(index)) }
        settle()
        onNodeWithTag("urnetwork_terms_card").assertIsDisplayed()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
