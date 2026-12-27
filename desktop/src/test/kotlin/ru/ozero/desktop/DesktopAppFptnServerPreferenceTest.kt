package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.FptnDesktopServerSelection

@OptIn(ExperimentalTestApi::class)
class DesktopAppFptnServerPreferenceTest {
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
    fun `FPTN server selection persists reloads and remains selected after a failed save`() {
        val primary = FptnDesktopServer("Primary server", "primary.example", 443, "primary-fingerprint", "US")
        val fallback = FptnDesktopServer("Fallback server", "fallback.example", 8443, "fallback-fingerprint", "GB")
        val tokenJson = """
            {"version":1,"username":"user","password":"synthetic-secret","servers":[
              {"name":"Primary server","host":"primary.example","port":443,
               "md5_fingerprint":"primary-fingerprint","country_code":"US"},
              {"name":"Fallback server","host":"fallback.example","port":8443,
               "md5_fingerprint":"fallback-fingerprint","country_code":"GB"}
            ]}
        """.trimIndent()
        DesktopFptnTokenStore().save("fptn:${Base64.getEncoder().encodeToString(tokenJson.toByteArray())}")
        val preferencesStore = DesktopPreferencesStore()
        preferencesStore.save(
            DesktopUserPreferences(
                fptnServerId = FptnDesktopServerSelection.serverId(primary),
            ),
        )
        val settingsFile = DesktopPaths.current.preferences()
        val displacedSettingsFile = settingsFile.resolveSibling("${settingsFile.fileName}.saved")

        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val settingsScrollState = ScrollState(0)
                val overviewScrollState = LazyListState()
                mainClock.autoAdvance = false
                setContent {
                    fixture.Content(
                        settingsScrollState = overviewScrollState,
                        fptnSettingsScrollState = settingsScrollState,
                    )
                }
                settle()
                openFptnSettings(overviewScrollState)
                assertSelectedFptnServer(primary, settingsScrollState)

                Files.move(settingsFile, displacedSettingsFile)
                try {
                    Files.createDirectory(settingsFile)
                    Files.writeString(settingsFile.resolve("blocker"), "prevent replacement")
                    onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(fallback)}")
                        .performSemanticsAction(SemanticsActions.OnClick)
                    settle()
                    scrollToEnd(settingsScrollState)
                    onNodeWithText("Не удалось сохранить сервер FPTN.").assertIsDisplayed()
                    assertSelectedFptnServer(primary, settingsScrollState)
                    assertEquals(
                        FptnDesktopServerSelection.serverId(primary),
                        DesktopPreferencesStore(displacedSettingsFile).load().fptnServerId,
                    )

                    Files.delete(settingsFile.resolve("blocker"))
                    Files.delete(settingsFile)
                    Files.move(displacedSettingsFile, settingsFile)
                    onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(fallback)}")
                        .performSemanticsAction(SemanticsActions.OnClick)
                    settle()
                    assertSelectedFptnServer(fallback, settingsScrollState)
                    assertTrue(onAllNodesWithText("Не удалось сохранить сервер FPTN.").fetchSemanticsNodes().isEmpty())
                    assertEquals(FptnDesktopServerSelection.serverId(fallback), preferencesStore.load().fptnServerId)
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
                val settingsScrollState = ScrollState(0)
                val overviewScrollState = LazyListState()
                mainClock.autoAdvance = false
                setContent {
                    fixture.Content(
                        settingsScrollState = overviewScrollState,
                        fptnSettingsScrollState = settingsScrollState,
                    )
                }
                settle()
                openFptnSettings(overviewScrollState)
                assertSelectedFptnServer(fallback, settingsScrollState)
                assertEquals(FptnDesktopServerSelection.serverId(fallback), preferencesStore.load().fptnServerId)
                onNodeWithTag("fptn_server_auto").performSemanticsAction(SemanticsActions.OnClick)
                settle()
                openFptnServerPicker(settingsScrollState)
                onNodeWithTag("fptn_server_auto").assertIsSelected()
                assertNull(preferencesStore.load().fptnServerId)
            }
        }
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                val settingsScrollState = ScrollState(0)
                val overviewScrollState = LazyListState()
                mainClock.autoAdvance = false
                setContent {
                    fixture.Content(
                        settingsScrollState = overviewScrollState,
                        fptnSettingsScrollState = settingsScrollState,
                    )
                }
                settle()
                openFptnSettings(overviewScrollState)
                openFptnServerPicker(settingsScrollState)
                onNodeWithTag("fptn_server_auto").assertIsSelected()
                assertNull(preferencesStore.load().fptnServerId)
            }
        }
    }

    private fun ComposeUiTest.openFptnSettings(overviewScrollState: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(overviewScrollState, "settings_fptn_row")
        onNodeWithTag("settings_fptn_row")
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        mainClock.advanceTimeBy(100)
        runOnIdle { scrollState.dispatchRawDelta(scrollState.maxValue.toFloat()) }
        mainClock.advanceTimeBy(100)
    }

    private fun ComposeUiTest.openFptnServerPicker(scrollState: ScrollState) {
        scrollToEnd(scrollState)
        onNodeWithTag("fptn_server_list").performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.assertSelectedFptnServer(expected: FptnDesktopServer, scrollState: ScrollState) {
        openFptnServerPicker(scrollState)
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(expected)}").assertIsSelected()
    }
}
