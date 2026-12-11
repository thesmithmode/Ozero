package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DESKTOP_SPLIT_TUNNEL_SCROLL_TAG
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.shared.routingui.SplitTunnelContentTags

@OptIn(ExperimentalTestApi::class)
class DesktopAppSplitTunnelSaveRecoveryTest {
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
    fun `failed split tunnel save preserves selection and a successful retry survives reload`() {
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                splitTunnelMode = DesktopSplitTunnelMode.ALL,
            ),
        )
        val settingsFile = DesktopPaths.current.preferences()
        val displacedSettingsFile = settingsFile.resolveSibling("${settingsFile.fileName}.saved")
        val allModeTag = SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "all"
        val bypassLanTag = SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "bypass_lan"

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = ScrollState(0)
                setContent { fixture.Content(splitTunnelScrollState = splitTunnelScroll) }
                settle()
                openSplitTunnel()
                onNodeWithTag(allModeTag).assertIsSelected()

                Files.move(settingsFile, displacedSettingsFile)
                try {
                    Files.createDirectory(settingsFile)
                    Files.writeString(settingsFile.resolve("blocker"), "prevent replacement")
                    onNodeWithTag(bypassLanTag).performClick()
                    settle()
                    val saveError = onNodeWithText("Не удалось сохранить режим раздельного туннелирования.")
                    scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, saveError)
                    saveError.assertIsDisplayed()
                    onNodeWithTag(allModeTag).assertIsSelected()
                    onNodeWithTag(bypassLanTag).assertIsNotSelected()
                    assertEquals(
                        DesktopSplitTunnelMode.ALL,
                        DesktopPreferencesStore(displacedSettingsFile).load().splitTunnelMode,
                    )

                    Files.delete(settingsFile.resolve("blocker"))
                    Files.delete(settingsFile)
                    Files.move(displacedSettingsFile, settingsFile)
                    val bypassLanOption = onNodeWithTag(bypassLanTag)
                    scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, bypassLanOption)
                    bypassLanOption.performClick()
                    settle()
                    onNodeWithTag(bypassLanTag).assertIsSelected()
                    assertEquals(
                        0,
                        onAllNodesWithText("Не удалось сохранить режим раздельного туннелирования.")
                            .fetchSemanticsNodes().size
                    )
                    assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, preferencesStore.load().splitTunnelMode)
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
                val splitTunnelScroll = ScrollState(0)
                setContent { fixture.Content(splitTunnelScrollState = splitTunnelScroll) }
                settle()
                openSplitTunnel()
                onNodeWithTag(bypassLanTag).assertIsSelected()
                assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, preferencesStore.load().splitTunnelMode)
            }
        }
    }

    private fun ComposeUiTest.openSplitTunnel() {
        onAllNodesWithText("Туннелирование").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        mainClock.advanceTimeBy(100)
        assertTrue(scrollState.maxValue > 0)
        scrollState.dispatchRawDelta(scrollState.maxValue.toFloat())
        mainClock.advanceTimeBy(100)
    }

}
