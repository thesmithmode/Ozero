package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DESKTOP_OPERA_SCROLL_CONTAINER_TAG
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppOperaSettingsPersistenceTest {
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
    fun `Opera settings retain a failed draft then save and reload region selection and endpoint`() {
        val preferencesStore = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(
            appMode = DesktopAppMode.EXPERT,
            operaServerAddress = "old.example,192.0.2.7:443",
        )
        preferencesStore.save(initial)
        val settingsFile = DesktopPaths.current.preferences()
        val displacedSettingsFile = settingsFile.resolveSibling("${settingsFile.fileName}.saved")
        val errorText = "Не удалось сохранить настройки Opera Proxy."

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val operaScroll = ScrollState(0)
                val settingsScroll = ScrollState(0)
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                        operaSettingsScrollState = operaScroll,
                    )
                }
                settle()
                openOperaSettings(settingsScroll)

                Files.move(settingsFile, displacedSettingsFile)
                try {
                    Files.createDirectory(settingsFile)
                    Files.writeString(settingsFile.resolve("blocker"), "prevent replacement")
                    clickOperaChip(operaScroll, "Азия")
                    val error = onNodeWithText(errorText)
                    scrollToTarget(operaScroll, DESKTOP_OPERA_SCROLL_CONTAINER_TAG, error)
                    error.assertIsDisplayed()
                    assertEquals(initial, DesktopPreferencesStore(displacedSettingsFile).load())

                    Files.delete(settingsFile.resolve("blocker"))
                    Files.delete(settingsFile)
                    Files.move(displacedSettingsFile, settingsFile)
                    clickOperaChip(operaScroll, "Азия")
                    assertEquals("AS", preferencesStore.load().operaRegion)
                    assertEquals("old.example,192.0.2.7:443", preferencesStore.load().operaServerAddress)
                    clickOperaChip(operaScroll, "Автоматически")
                    assertNull(preferencesStore.load().operaServerAddress)
                    clickOperaChip(operaScroll, "Случайный")
                    assertEquals("AS", preferencesStore.load().operaRegion)
                    assertEquals("RANDOM", preferencesStore.load().operaSelection)
                    assertEquals(0, onAllNodesWithText(errorText).fetchSemanticsNodes().size)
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
                val operaScroll = ScrollState(0)
                val settingsScroll = ScrollState(0)
                setContent {
                    fixture.Content(
                        settingsScrollState = settingsScroll,
                        operaSettingsScrollState = operaScroll,
                    )
                }
                settle()
                openOperaSettings(settingsScroll)
                val random = onNodeWithText("Случайный")
                scrollToTarget(operaScroll, DESKTOP_OPERA_SCROLL_CONTAINER_TAG, random)
                random.assertIsDisplayed()
                assertEquals("AS", preferencesStore.load().operaRegion)
                assertEquals("RANDOM", preferencesStore.load().operaSelection)
                assertNull(preferencesStore.load().operaServerAddress)
            }
        }
    }

    private fun ComposeUiTest.clickOperaChip(operaScroll: ScrollState, label: String) {
        val chip = onNodeWithText(label)
        scrollToTarget(operaScroll, DESKTOP_OPERA_SCROLL_CONTAINER_TAG, chip)
        chip.performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.openOperaSettings(settingsScroll: ScrollState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.OPERA)
        onNodeWithTag(DesktopSettingsNavTestTags.OPERA)
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
