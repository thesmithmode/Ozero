package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopHomeParametersNavigationMatrixTest {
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

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    @Test
    @Timeout(value = 900, unit = TimeUnit.SECONDS)
    fun `home parameters dock opens each selected engine settings destination`() {
        val cases = listOf(
            null to "Auto-режим",
            DesktopEngineOption.BYEDPI.name to "ByeDPI args",
            DesktopEngineOption.URNETWORK.name to "URnetwork",
            DesktopEngineOption.WARP.name to "WARP",
            DesktopEngineOption.MASTERDNS.name to "MasterDNS",
            DesktopEngineOption.SINGBOX.name to "Sing-box",
            DesktopEngineOption.FPTN.name to "FPTN",
            DesktopEngineOption.OPERA.name to "Opera Proxy",
            DesktopEngineOption.TGWSS.name to "Telegram WSS",
            DesktopEngineOption.MASQUE.name to "WARP 2 (MASQUE)",
            DesktopEngineOption.GFVPN.name to "gfVPN",
        )

        cases.forEach { (engineId, destinationTitle) ->
            DesktopPreferencesStore().save(
                DesktopUserPreferences(manualEngineId = engineId, appMode = DesktopAppMode.EXPERT),
            )
            DesktopAppTestFixture(home).use { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    setContent { fixture.Content() }
                    settle()

                    onNode(hasText("Параметры") and hasClickAction()).performClick()
                    settle()
                    onNodeWithText(destinationTitle).assertIsDisplayed()
                    onNodeWithContentDescription("Назад").performClick()
                    settle()
                    onNode(hasText("Главная") and hasClickAction()).assertExists()
                }
            }
        }
    }
}
