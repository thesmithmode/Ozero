package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppAppearancePreferenceTest {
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
    fun `language preference persists reloads and rejects failed replacement without losing other settings`() {
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                languageTag = "ru",
                appMode = DesktopAppMode.EXPERT,
                colorMode = DesktopColorMode.LIGHT,
            ),
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val settingsScrollState = ScrollState(0)
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = settingsScrollState) }
                settle()
                openSettings()
                scrollToEnd(settingsScrollState)
                onAllNodesWithText("Язык").filterToOne(hasClickAction()).performClick()
                settle()
                onAllNodesWithText("English").filterToOne(isSelectable()).performClick()
                settle()
                assertEquals("en", preferencesStore.load().languageTag)
                assertEquals(DesktopColorMode.LIGHT, preferencesStore.load().colorMode)
                assertEquals(DesktopAppMode.EXPERT, preferencesStore.load().appMode)
            }
        }

        val settingsFile = DesktopPaths.current.preferences()
        val settingsDirectory = settingsFile.parent
        val displacedDirectory = settingsDirectory.resolveSibling("${settingsDirectory.fileName}.saved")
        val savedEnglishBytes = Files.readAllBytes(settingsFile)

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val settingsScrollState = ScrollState(0)
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = settingsScrollState) }
                settle()
                openSettings("Settings")
                scrollToEnd(settingsScrollState)
                // Restored English UI: the Android "Language" row opens the same list.
                onAllNodesWithText("Language").filterToOne(hasClickAction()).performClick()
                settle()
                onAllNodesWithText("English").filterToOne(isSelectable()).assertIsSelected()

                Files.move(settingsDirectory, displacedDirectory)
                try {
                    Files.writeString(settingsDirectory, "blocked preferences directory")
                    onAllNodesWithText("Deutsch").filterToOne(isSelectable()).performClick()
                    settle()
                    onAllNodesWithText("English").filterToOne(isSelectable()).assertIsSelected()
                    onNodeWithText("Не удалось сохранить язык интерфейса.").assertIsDisplayed()
                    assertArrayEquals(
                        savedEnglishBytes,
                        Files.readAllBytes(displacedDirectory.resolve(settingsFile.fileName)),
                    )
                } finally {
                    Files.deleteIfExists(settingsDirectory)
                    Files.move(displacedDirectory, settingsDirectory)
                }
            }
        }

        assertArrayEquals(savedEnglishBytes, Files.readAllBytes(settingsFile))
        assertEquals("en", preferencesStore.load().languageTag)
        assertEquals(DesktopColorMode.LIGHT, preferencesStore.load().colorMode)
    }

    private fun ComposeUiTest.openSettings(label: String = "Настройки") {
        onAllNodesWithText(label).filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        mainClock.advanceTimeBy(100)
        scrollState.dispatchRawDelta(scrollState.maxValue.toFloat())
        mainClock.advanceTimeBy(100)
    }
}
