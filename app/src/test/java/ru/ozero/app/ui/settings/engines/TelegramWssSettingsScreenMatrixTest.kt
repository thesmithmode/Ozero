package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TelegramWssSettingsScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `connection matrix only offers a Telegram proxy for a positive TGWSS SOCKS port in proxy mode`() {
        val state = mutableStateOf<TunnelState>(TunnelState.Idle)
        val mode = mutableStateOf(TrafficMode.TUN)
        composeRule.setContent {
            OzeroTheme {
                TelegramWssSettingsScreen(
                    state = state.value,
                    trafficMode = mode.value,
                    onBack = {},
                    onOpenSplitTunnel = {},
                    onOpenWarp = {},
                )
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val address = { port: Int -> app.getString(R.string.tgwss_address, port) }
        val notRunning = app.getString(R.string.tgwss_not_running)
        val connected = app.getString(R.string.main_status_connected)

        val cases = listOf(
            Case(TunnelState.Idle, TrafficMode.PROXY, notRunning),
            Case(TunnelState.Connecting(EngineId.TGWSS), TrafficMode.PROXY, notRunning),
            Case(TunnelState.Connected(EngineId.WARP, 1080), TrafficMode.PROXY, notRunning),
            Case(TunnelState.Connected(EngineId.TGWSS, 0), TrafficMode.PROXY, notRunning),
            Case(TunnelState.Connected(EngineId.TGWSS, -1), TrafficMode.PROXY, notRunning),
            Case(TunnelState.Connected(EngineId.TGWSS, 1080), TrafficMode.PROXY, address(1080)),
            Case(TunnelState.Connected(EngineId.TGWSS, 1080), TrafficMode.TUN, connected),
        )
        cases.forEach { case ->
            composeRule.runOnIdle {
                state.value = case.state
                mode.value = case.mode
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(case.expected).assertIsDisplayed()
            val openButton = app.getString(R.string.tgwss_open)
            val connected = case.state as? TunnelState.Connected
            val shouldOfferOpenButton = case.mode == TrafficMode.PROXY &&
                connected?.takeIf { it.engineId == EngineId.TGWSS && it.socksPort > 0 } != null
            if (shouldOfferOpenButton) {
                composeRule.onNodeWithText(openButton).assertIsDisplayed()
            } else {
                composeRule.onAllNodesWithText(openButton).assertCountEquals(0)
            }
        }
    }

    @Test
    fun `split tunnel and WARP navigation actions remain reachable`() {
        val splitCalls = AtomicInteger()
        val warpCalls = AtomicInteger()
        composeRule.setContent {
            OzeroTheme {
                TelegramWssSettingsScreen(
                    state = TunnelState.Idle,
                    trafficMode = TrafficMode.TUN,
                    onBack = {},
                    onOpenSplitTunnel = { splitCalls.incrementAndGet() },
                    onOpenWarp = { warpCalls.incrementAndGet() },
                )
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithText(app.getString(R.string.settings_split_tunnel_title)).performClick()
        composeRule.onNodeWithText(app.getString(R.string.settings_warp_title)).performClick()
        assertEquals(1, splitCalls.get())
        assertEquals(1, warpCalls.get())
    }

    private data class Case(
        val state: TunnelState,
        val mode: TrafficMode,
        val expected: String,
    )
}
