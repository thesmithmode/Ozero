package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppSettingsDestinationCoverageMatrixTest {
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
    fun `every settings destination selects its desktop screen without external actions`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(manualEngineId = null, warpTransportId = "WARP"))
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()

                SettingsDestination.entries.forEach { destination ->
                    runOnIdle { fixture.navigationState.openHomeDestination(destination) }
                    settle()
                    val title = if (destination == SettingsDestination.Masque) "WARP" else destination.title
                    val titleNodes = onAllNodesWithText(title)
                    val matchCount = titleNodes.fetchSemanticsNodes().size
                    assertTrue(matchCount > 0, "No screen title found for ${destination.name}")
                    assertTrue(
                        (0 until matchCount).any { index ->
                            runCatching { titleNodes[index].assertIsDisplayed() }.isSuccess
                        },
                        "No visible screen title found for ${destination.name}",
                    )
                    if (destination == SettingsDestination.Masque) {
                        onNodeWithTag("warp_transport_awg").assertIsDisplayed().assertIsSelected()
                        onNodeWithTag("warp_transport_masque").performClick()
                        settle()
                        onNodeWithTag("warp_transport_masque").assertIsDisplayed().assertIsSelected()
                        onNodeWithText("Зарегистрировать WARP").assertExists()
                        assertTrue(DesktopPreferencesStore().load().warpTransportId == "WARP")
                    }
                }
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(100)
        waitForIdle()
    }
}
