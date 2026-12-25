package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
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
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX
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
    fun `legacy gfVPN picker keeps unsaved draft until clear callback persists an empty selection`() {
        val options = desktopGfVpnServerOptions()
        val savedOption = options.first()
        val draftOption = options.first { it.id != savedOption.id }
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                lastEngineId = "gfvpn",
                selectedServerId = savedOption.id,
            ),
        )

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val state = fixture.contentState()
                setContent {
                    OzeroDesktopTheme {
                        ru.ozero.desktop.settings.DesktopServersScreen(
                            selectedServerId = state.selectedDesktopServerId,
                            savedServerId = state.savedDesktopServerId,
                            preferencesError = state.desktopServerSelectionError,
                            onServerSelect = { state.selectedDesktopServerId = it },
                            onSaveSelection = state.saveDesktopServerSelection,
                            onClearSelection = state.clearDesktopServerSelection,
                        )
                    }
                }
                settle()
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

                val path = ru.ozero.desktop.settings.DesktopPaths.current.preferences()
                val original = path.resolveSibling("${path.fileName}.original")
                java.nio.file.Files.move(path, original)
                try {
                    java.nio.file.Files.createDirectory(path)
                    java.nio.file.Files.writeString(path.resolve("blocker"), "occupied")
                    onNodeWithText("Очистить выбор").performSemanticsAction(SemanticsActions.OnClick)
                    settle()
                    val message = "Не удалось очистить выбор сервера в настройках ПК."
                    assertEquals(message, state.desktopServerSelectionError)
                    onNodeWithText(message).assertIsDisplayed()
                    onNodeWithTag(DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG).assertTextContains(draftOption.label)
                } finally {
                    java.nio.file.Files.deleteIfExists(path.resolve("blocker"))
                    java.nio.file.Files.deleteIfExists(path)
                    java.nio.file.Files.move(original, path)
                }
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
                val state = fixture.contentState()
                setContent {
                    OzeroDesktopTheme {
                        ru.ozero.desktop.settings.DesktopServersScreen(
                            selectedServerId = state.selectedDesktopServerId,
                            savedServerId = state.savedDesktopServerId,
                            preferencesError = state.desktopServerSelectionError,
                            onServerSelect = { state.selectedDesktopServerId = it },
                            onSaveSelection = state.saveDesktopServerSelection,
                            onClearSelection = state.clearDesktopServerSelection,
                        )
                    }
                }
                settle()
                onNodeWithText("Выберите сервер").assertIsDisplayed()
                onNodeWithText("Сервер не выбран").assertIsDisplayed()
                onNodeWithText("Очистить выбор").assertIsNotEnabled()
                assertEquals(null, preferencesStore.load().selectedServerId)
            }
        }
    }

    @Test
    fun `settings opens writable current catalogue and selection survives restart without changing legacy choice`() {
        val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@127.0.0.1:9#QA"
        val node = GfVpnShareLinks.parse(link)
        val store = DesktopGfVpnSettingsStore()
        store.save(GfVpnV2Settings(manualLinks = link))
        val prefs = DesktopPreferencesStore()
        prefs.save(DesktopUserPreferences(lastEngineId = "gfvpn", selectedServerId = "DE7"))
        repeat(2) { pass ->
            DesktopAppTestFixture(home).use { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    setContent { fixture.Content() }
                    settle()
                    if (pass == 0) {
                        runOnIdle { fixture.navigationState.openSettingsTab(DesktopTab.Servers) }
                        settle()
                    } else {
                        openGfVpnSettings()
                    }
                    val choice = onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + node.key)
                    if (pass == 0) {
                        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "auto").assertIsSelected()
                        choice.performSemanticsAction(SemanticsActions.OnClick)
                        settle()
                    }
                    choice.assertIsSelected()
                    assertEquals(node.key, store.load().selection)
                    assertEquals("DE7", prefs.load().selectedServerId)
                }
            }
        }
    }

    private fun ComposeUiTest.openGfVpnSettings() {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onNodeWithTag("settings_gfvpn_row")
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onNodeWithText("Серверы").assertIsDisplayed()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
