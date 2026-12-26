package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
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

        val active = mutableStateOf("home")
        composeRule.setContent {
            OzeroTheme {
                BottomDock(
                    tabs = tabs,
                    activeTabId = active.value,
                    onTabSelected = { selected += it },
                    adaptiveLabels = active.value == "settings",
                )
            }
        }

        composeRule.onNodeWithTag(BOTTOM_DOCK_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}home").assertIsSelected()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}settings").assertIsNotSelected()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}settings").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("settings"), selected)

        composeRule.runOnIdle { active.value = "settings" }
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}settings").assertIsSelected()
        composeRule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}home").performClick()
        assertEquals(listOf("settings", "home"), selected)
    }

    @Test
    fun `engine chips render auto and ordered engines and forward selection`() {
        val selected = mutableListOf<EngineId?>()
        val current = mutableStateOf<EngineId?>(null)
        val order = listOf(EngineId.WARP, EngineId.MASQUE, EngineId.BYEDPI, EngineId.SINGBOX)
        val visible = listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.SINGBOX)

        composeRule.setContent {
            OzeroTheme {
                EngineChipsRow(selectedEngine = current.value, engineOrder = order, onSelect = { selected += it })
            }
        }

        composeRule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW).assertIsDisplayed()
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}AUTO").assertIsSelected()
        val row = composeRule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW)
        visible.forEachIndexed { index, engine ->
            row.performScrollToIndex(index + 1)
            composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}${engine.name}")
                .assertIsNotSelected()
                .assertIsEnabled()
                .performClick()
        }
        row.performScrollToIndex(0)
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}AUTO").performClick()
        assertEquals(listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.SINGBOX, null), selected)

        composeRule.runOnIdle { current.value = EngineId.BYEDPI }
        row.performScrollToIndex(1)
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}BYEDPI").assertIsSelected()
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}WARP").assertIsNotSelected()
        composeRule.runOnIdle { current.value = EngineId.MASQUE }
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}MASQUE").assertDoesNotExist()
        composeRule.onNodeWithTag("${MainScreenTestTags.ENGINE_CHIP_PREFIX}WARP").assertIsSelected().performClick()
        assertEquals(EngineId.MASQUE, selected.last())
    }

    @Test
    fun `proxy endpoint hides for ineligible states and copies valid local endpoint`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val connected = TunnelState.Connected(EngineId.WARP, socksPort = 1080)

        val endpoint = mutableStateOf<Triple<TrafficMode, TunnelState, SwitchingTransition?>>(
            Triple(TrafficMode.TUN, connected, null),
        )
        composeRule.setContent {
            val (mode, state, switching) = endpoint.value
            OzeroTheme { ProxyEndpointCard(mode, state, switching) }
        }

        listOf(
            Triple(TrafficMode.TUN, connected, null),
            Triple(TrafficMode.PROXY, connected, SwitchingTransition(null, null)),
            Triple(TrafficMode.PROXY, TunnelState.Idle, null),
            Triple(TrafficMode.PROXY, TunnelState.Connected(EngineId.WARP, 0), null),
            Triple(TrafficMode.PROXY, TunnelState.Connected(EngineId.WARP, 65536), null),
        ).forEach { scenario ->
            composeRule.runOnIdle { endpoint.value = scenario }
            composeRule.onNodeWithTag(MainScreenTestTags.PROXY_ENDPOINT_CARD).assertDoesNotExist()
        }

        composeRule.runOnIdle { endpoint.value = Triple(TrafficMode.PROXY, connected, null) }
        composeRule.onNodeWithTag(MainScreenTestTags.PROXY_ENDPOINT_CARD).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.main_proxy_endpoint_port, 1080)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.main_proxy_endpoint_copy)).performClick()
        composeRule.waitForIdle()
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        assertEquals("127.0.0.1:1080", clipboard.primaryClip?.getItemAt(0)?.text)
    }

    @Test
    fun endpointReplacementCopiesOnlyTheCurrentPortAndHidesDuringReconnect() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val clipboard = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        val tunnel = mutableStateOf<TunnelState>(TunnelState.Connected(EngineId.WARP, 1))
        composeRule.setContent {
            OzeroTheme { ProxyEndpointCard(TrafficMode.PROXY, tunnel.value, null) }
        }

        fun copy(port: Int) {
            composeRule.onNodeWithText(app.getString(R.string.main_proxy_endpoint_port, port)).assertIsDisplayed()
            composeRule.onNodeWithText(app.getString(R.string.main_proxy_endpoint_copy)).performClick()
            composeRule.runOnIdle {
                assertEquals("127.0.0.1:$port", clipboard.primaryClip?.getItemAt(0)?.text.toString())
            }
        }

        copy(1)
        composeRule.runOnIdle { tunnel.value = TunnelState.Connected(EngineId.OPERA, 65535) }
        composeRule.onNodeWithText(app.getString(R.string.main_proxy_endpoint_port, 1)).assertDoesNotExist()
        copy(65535)
        for (next in listOf(
            TunnelState.Disconnecting,
            TunnelState.Probing(),
            TunnelState.Connecting(EngineId.OPERA),
            TunnelState.Failed(EngineId.OPERA, "offline"),
            TunnelState.Connected(EngineId.OPERA, -1),
        )) {
            composeRule.runOnIdle { tunnel.value = next }
            composeRule.onNodeWithTag(MainScreenTestTags.PROXY_ENDPOINT_CARD).assertDoesNotExist()
            composeRule.onNodeWithText(app.getString(R.string.main_proxy_endpoint_copy)).assertDoesNotExist()
        }
        composeRule.runOnIdle { tunnel.value = TunnelState.Connected(EngineId.OPERA, 8080) }
        copy(8080)
    }
}
