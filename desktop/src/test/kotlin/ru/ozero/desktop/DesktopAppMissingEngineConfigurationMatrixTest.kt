package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopAppMissingEngineConfigurationMatrixTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private var originalHome: String? = null

    @BeforeEach
    fun isolateUserHome() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it must be unset for an isolated app test")
        }
        originalHome = System.getProperty("user.home")
    }

    @AfterEach
    fun restoreUserHome() {
        originalHome?.let { System.setProperty("user.home", it) }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `manual engines without required profiles explain setup and never start a session`() {
        val cases = listOf(
            "SINGBOX" to "Импортируйте или выберите профиль Sing-box в его настройках.",
            "MASQUE" to "Добавьте профиль WARP 2 (MASQUE) в настройках движка.",
            "MASTERDNS" to "Настройте конфигурацию и резолверы MasterDNS.",
            "FPTN" to "Импортируйте токен FPTN и выберите сервер в настройках движка.",
        )

        cases.forEach { (engineId, expectedMessage) ->
            val isolatedHome = temporaryDirectory.resolve(engineId.lowercase())
            Files.createDirectories(isolatedHome)
            System.setProperty("user.home", isolatedHome.toString())
            DesktopPreferencesStore().save(
                DesktopUserPreferences(
                    appMode = DesktopAppMode.EXPERT,
                    manualEngineId = engineId,
                ),
            )

            DesktopAppTestFixture(isolatedHome).use { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    setContent { fixture.Content() }
                    settle()

                    onNodeWithContentDescription("Подключить VPN").performClick()
                    settle()
                    onNodeWithText("Подробнее").performClick()
                    onNodeWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertTextEquals(expectedMessage)
                    assertEquals(engineId, DesktopPreferencesStore().load().manualEngineId)
                }

                assertEquals(DesktopVpnController.State.STOPPED, fixture.connection.snapshot().state)
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
