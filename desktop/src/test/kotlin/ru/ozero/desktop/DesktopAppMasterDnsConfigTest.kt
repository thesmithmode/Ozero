package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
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
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.DesktopMasterDnsConfigStore
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppMasterDnsConfigTest {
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
    fun `MasterDNS config rejects invalid resolver and persists a valid retry`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val configStore = DesktopMasterDnsConfigStore()
        val initial = DesktopMasterDnsConfig("server = true", listOf("1.1.1.1"))
        configStore.save(initial)

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val settingsScrollState = ScrollState(0)
                mainClock.autoAdvance = false
                setContent { fixture.Content(masterDnsSettingsScrollState = settingsScrollState) }
                settle()
                openMasterDnsSettings()

                onNode(hasSetTextAction() and hasText("1.1.1.1"))
                    .performTextReplacement("invalid resolver")
                onNodeWithText("Сохранить конфигурацию")
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                scrollToEnd(settingsScrollState)
                onNodeWithText("Не удалось сохранить конфигурацию MasterDNS.").assertIsDisplayed()
                assertEquals(initial, configStore.load())

                onNode(hasSetTextAction() and hasText("invalid resolver"))
                    .performTextReplacement("8.8.8.8")
                onNodeWithText("Сохранить конфигурацию")
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                assertEquals(DesktopMasterDnsConfig("server = true", listOf("8.8.8.8")), configStore.load())
                assertEquals(
                    0,
                    onAllNodesWithText("Не удалось сохранить конфигурацию MasterDNS.").fetchSemanticsNodes().size,
                )
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val settingsScrollState = ScrollState(0)
                mainClock.autoAdvance = false
                setContent { fixture.Content(masterDnsSettingsScrollState = settingsScrollState) }
                settle()
                openMasterDnsSettings()
                onNode(hasSetTextAction() and hasText("server = true"))
                    .assertIsDisplayed()
                onNode(hasSetTextAction() and hasText("8.8.8.8"))
                    .assertIsDisplayed()
                assertEquals(DesktopMasterDnsConfig("server = true", listOf("8.8.8.8")), configStore.load())
            }
        }
    }

    private fun ComposeUiTest.openMasterDnsSettings() {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onAllNodesWithText("MasterDNS", substring = true)
            .filterToOne(hasClickAction() and !isSelectable())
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
