package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DESKTOP_SPLIT_TUNNEL_SCROLL_TAG
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingPolicyEditorTags

@OptIn(ExperimentalTestApi::class)
class DesktopAppRoutingPolicyEditorTest {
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
    fun `routing action saves through app root and invalid import keeps saved policy`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val policyFile = home.resolve(".config/ozero/desktop/routing-policy.json")
        val routingPolicyStore = DesktopRoutingPolicyStore(policyFile)

        DesktopAppTestFixture(home, routingPolicyStore = routingPolicyStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = ScrollState(0)
                setContent { fixture.Content(splitTunnelScrollState = splitTunnelScroll) }
                settle()
                openRoutingSettings()
                val blockOption = onNodeWithText("Блокировать")
                scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, blockOption)
                blockOption.performClick()
                assertEquals(RoutingGroupAction.Block, routingPolicyStore.loadConfig().finalAction)
                val savedBytes = Files.readAllBytes(policyFile)

                scrollToEnd(splitTunnelScroll)
                onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
                onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).performTextInput("{invalid")
                scrollToEnd(splitTunnelScroll)
                onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performClick()
                val importError = onNodeWithText("Некорректный JSON. Проверьте синтаксис и повторите импорт.")
                scrollToTarget(splitTunnelScroll, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, importError)
                importError.assertIsDisplayed()
                assertArrayEquals(savedBytes, Files.readAllBytes(policyFile))
            }
        }

        DesktopAppTestFixture(home, routingPolicyStore = routingPolicyStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val splitTunnelScroll = ScrollState(0)
                setContent { fixture.Content(splitTunnelScrollState = splitTunnelScroll) }
                settle()
                openRoutingSettings()
                scrollToEnd(splitTunnelScroll)
                val blockAction = onNodeWithText("Блокировать").fetchSemanticsNode()
                assertTrue(blockAction.config[SemanticsProperties.Selected])
                assertEquals(RoutingGroupAction.Block, routingPolicyStore.loadConfig().finalAction)
            }
        }
    }

    private fun ComposeUiTest.openRoutingSettings() {
        onNodeWithText("Туннелирование").performClick()
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.scrollToEnd(scrollState: ScrollState) {
        mainClock.advanceTimeBy(100)
        scrollState.dispatchRawDelta(scrollState.maxValue.toFloat())
        mainClock.advanceTimeBy(100)
    }
}
