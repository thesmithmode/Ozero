package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DESKTOP_GFVPN_SERVER_OPTION_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.desktopGfVpnServerOptions

@OptIn(ExperimentalTestApi::class)
class DesktopAppGfVpnSelectionTest {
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
    fun `gfVPN picker keeps unsaved draft until clear callback persists an empty selection`() {
        val options = desktopGfVpnServerOptions()
        val savedOption = options.first()
        val draftOption = options.first { it.id != savedOption.id }
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                lastEngineId = "gfvpn",
                selectedServerId = savedOption.id,
            ),
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                openServersSettings()
                onAllNodesWithText(savedOption.label).assertCountEquals(2)
                onNodeWithText("Сохранить выбор").assertIsNotEnabled()

                onNodeWithTag(DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG)
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithTag("$DESKTOP_GFVPN_SERVER_OPTION_TEST_TAG_PREFIX${draftOption.id}")
                    .performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithTag(DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG).assertTextContains(draftOption.label)
                onNodeWithText("Сохранить выбор").assertIsNotEnabled()
                assertEquals(savedOption.id, preferencesStore.load().selectedServerId)

                onNodeWithText("Очистить выбор").performSemanticsAction(SemanticsActions.OnClick)
                settle()
                onNodeWithTag(DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG).assertTextContains("Выберите сервер")
                onNodeWithText("Сервер не выбран").assertIsDisplayed()
                onNodeWithText("Сохранить выбор").assertIsNotEnabled()
                onNodeWithText("Очистить выбор").assertIsNotEnabled()
                assertEquals(DesktopEngineOption.GFVPN.name.lowercase(), preferencesStore.load().lastEngineId)
                assertEquals(null, preferencesStore.load().selectedServerId)
            }
        }

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                openServersSettings()
                onNodeWithText("Выберите сервер").assertIsDisplayed()
                onNodeWithText("Сервер не выбран").assertIsDisplayed()
                onNodeWithText("Очистить выбор").assertIsNotEnabled()
                assertEquals(null, preferencesStore.load().selectedServerId)
            }
        }
    }

    private fun ComposeUiTest.openServersSettings() {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onAllNodesWithText("Серверы / Double-hop").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onNodeWithText("Серверы").assertIsDisplayed()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
