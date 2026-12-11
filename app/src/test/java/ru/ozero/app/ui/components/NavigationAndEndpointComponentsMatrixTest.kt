package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NavigationAndEndpointComponentsMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `bottom dock reports active tab and forwards every selection in both label modes`() {
        val tabs = listOf(
            DockTab("home", Icons.Default.Home, "Home"),
            DockTab("settings", Icons.Default.Settings, "Settings"),
        )
        val selected = mutableListOf<String>()

        composeRule.setContent {
            OzeroTheme {
                BottomDock(tabs, activeTabId = "home", onTabSelected = { selected += it })
            }
        }

        composeRule.onNodeWithTag(BOTTOM_DOCK_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}home").assertIsSelected()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}settings").assertIsNotSelected()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}settings").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("settings"), selected)

        composeRule.setContent {
            OzeroTheme {
                BottomDock(
                    tabs = tabs,
                    activeTabId = "settings",
                    onTabSelected = { selected += it },
                    adaptiveLabels = true,
                )
            }
        }
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}settings").assertIsSelected()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}home").performClick()
        assertEquals(listOf("settings", "home"), selected)
    }

    @Test
    fun `engine chips render auto and ordered engines and forward selection`() {
        val selected = mutableListOf<EngineId?>()
        val order = listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.SINGBOX)

        composeRule.setContent {
            OzeroTheme {
                EngineChipsRow(selectedEngine = null, engineOrder = order, onSelect = { selected += it })
            }
        }

        composeRule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW).assertIsDisplayed()
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}AUTO").assertIsSelected()
        order.forEach { engine ->
            composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}${engine.name}")
                .performScrollTo()
                .assertIsNotSelected()
                .performClick()
        }
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}AUTO").performClick()
        assertEquals(listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.SINGBOX, null), selected)

        composeRule.setContent {
            OzeroTheme {
                EngineChipsRow(selectedEngine = EngineId.BYEDPI, engineOrder = order, onSelect = { selected += it })
            }
        }
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}BYEDPI").assertIsSelected()
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}WARP").assertIsNotSelected()
    }

    @Test
    fun `proxy endpoint hides for ineligible states and copies valid local endpoint`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val connected = TunnelState.Connected(EngineId.WARP, socksPort = 1080)

        listOf(
            Triple(TrafficMode.TUN, connected, null),
            Triple(TrafficMode.PROXY, connected, SwitchingTransition(null, null)),
            Triple(TrafficMode.PROXY, TunnelState.Idle, null),
            Triple(TrafficMode.PROXY, TunnelState.Connected(EngineId.WARP, 0), null),
            Triple(TrafficMode.PROXY, TunnelState.Connected(EngineId.WARP, 65536), null),
        ).forEach { (mode, state, switching) ->
            composeRule.setContent {
                OzeroTheme { ProxyEndpointCard(mode, state, switching) }
            }
            composeRule.onNodeWithTag(MainScreenTestTags.PROXY_ENDPOINT_CARD).assertDoesNotExist()
        }

        composeRule.setContent {
            OzeroTheme { ProxyEndpointCard(TrafficMode.PROXY, connected, switching = null) }
        }
        composeRule.onNodeWithTag(MainScreenTestTags.PROXY_ENDPOINT_CARD).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.main_proxy_endpoint_port, 1080)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.main_proxy_endpoint_copy)).performClick()
        composeRule.waitForIdle()
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        assertEquals("127.0.0.1:1080", clipboard.primaryClip?.getItemAt(0)?.text)
    }
}
