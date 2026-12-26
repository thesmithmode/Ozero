package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.SettingsUiState
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxAdvancedSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpSettingsUiState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineSettingsScreensComposeMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `WARP empty progress and configured states switch visible controls`() {
        val viewModel = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(WarpSettingsUiState())
        val cooldown = MutableStateFlow(0L)
        every { viewModel.uiState } returns state
        every { viewModel.cooldownRemainingMs } returns cooldown
        composeRule.setContent { OzeroTheme { WarpEngineSettingsScreen(onBack = {}, viewModel = viewModel) } }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val generate = composeRule.onNodeWithTag("warp_generate_button")
        val importEmpty = composeRule.onNodeWithTag("warp_import_button_empty")

        composeRule.onNodeWithText(app.getString(R.string.warp_no_config)).assertIsDisplayed()
        generate.assertIsDisplayed()
        importEmpty.assertIsDisplayed()

        composeRule.runOnIdle {
            state.value = WarpSettingsUiState(
                isRegistering = true,
                progressMirror = "2/4",
                progressCurrent = 2,
                progressTotal = 4,
            )
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("warp_generate_button").assertCountEquals(0)
        composeRule.onAllNodesWithTag("warp_import_button_empty").assertCountEquals(0)
        composeRule.onNodeWithTag("warp_cancel_button").assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.warp_progress_mirror_fmt, "2/4")).assertIsDisplayed()

        val config = WarpConfig(
            privateKey = "private",
            peerPublicKey = "peer",
            peerEndpoint = "example.org:443",
            interfaceAddressV4 = "10.0.0.2/32",
            interfaceAddressV6 = "fd00::2/128",
        )
        composeRule.runOnIdle {
            state.value = WarpSettingsUiState(
                slots = listOf(WarpConfigSlot(id = "slot-1", name = "Primary", config = config, isActive = true)),
                activeSlotId = "slot-1",
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Primary").assertIsDisplayed()
        composeRule.onNodeWithTag("warp_generate_button").assertIsDisplayed()
        composeRule.onAllNodesWithTag("warp_cancel_button").assertCountEquals(0)
    }

    @Test
    fun `combined WARP settings switches transport without merging profiles`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
        every { masque.state } returns MutableStateFlow(MasqueSettingsUiState(loaded = true))
        val settings = mockk<SettingsViewModel>(relaxed = true)
        every { settings.uiState } returns MutableStateFlow(SettingsUiState.Content(SettingsModel()))

        composeRule.setContent {
            OzeroTheme {
                WarpMasqueSettingsScreen(
                    onBack = {},
                    warpViewModel = warp,
                    masqueViewModel = masque,
                    settingsViewModel = settings,
                )
            }
        }

        composeRule.onNodeWithTag("warp_transport_awg").assertIsSelected()
        composeRule.onNodeWithText(WARP_MASQUE_TRANSPORT_LABEL).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.warp_no_config)).assertIsDisplayed()
        composeRule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        composeRule.onNodeWithTag("warp_transport_awg").assertIsDisplayed()
        composeRule.onNodeWithTag("warp_transport_apply").performClick()
        verify { settings.onWarpTransportSelect(EngineId.MASQUE) }
        composeRule.onNodeWithText(app.getString(R.string.masque_register)).assertIsDisplayed()
        composeRule.onNodeWithTag("warp_transport_awg").performClick().assertIsSelected()
        composeRule.onNodeWithText(app.getString(R.string.warp_no_config)).assertIsDisplayed()
        verify(exactly = 0) { masque.register() }
    }

    @Test
    fun `combined WARP screen keeps a MASQUE choice pending until apply`() {
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
        every { masque.state } returns MutableStateFlow(MasqueSettingsUiState(loaded = true))
        val settings = mockk<SettingsViewModel>(relaxed = true)
        every { settings.uiState } returns MutableStateFlow(
            SettingsUiState.Content(SettingsModel(manualEngine = EngineId.MASQUE, warpTransport = EngineId.MASQUE)),
        )

        composeRule.setContent {
            OzeroTheme {
                WarpMasqueSettingsScreen(
                    onBack = {},
                    warpViewModel = warp,
                    masqueViewModel = masque,
                    settingsViewModel = settings,
                )
            }
        }

        composeRule.onNodeWithTag("warp_transport_masque").assertIsSelected()
        composeRule.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        composeRule.onNodeWithTag("warp_transport_awg").performClick().assertIsSelected()
        composeRule.onNodeWithTag("warp_transport_apply").assertIsDisplayed().performClick()

        verify(exactly = 1) { settings.onWarpTransportSelect(EngineId.WARP) }
        val app = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithText(app.getString(R.string.warp_no_config)).assertIsDisplayed()
    }

    @Test
    fun `singbox advanced action matrix gates work and handles restore confirmation`() {
        val viewModel = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState())
        every { viewModel.state } returns state
        composeRule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = {}, viewModel = viewModel) } }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val ping = composeRule.onNodeWithTag("singbox_adv_ping_all")
        val refresh = composeRule.onNodeWithTag("singbox_adv_refresh_all")
        ping.assertIsNotEnabled()
        refresh.assertIsNotEnabled()

        composeRule.runOnIdle {
            state.value = state.value.copy(groups = listOf(SubscriptionGroup(id = 7, name = "Group")))
        }
        composeRule.waitForIdle()
        ping.assertIsEnabled()
        refresh.assertIsEnabled()

        composeRule.runOnIdle { state.value = state.value.copy(isPinging = setOf(7L)) }
        composeRule.waitForIdle()
        ping.assertIsNotEnabled()
        refresh.assertIsEnabled()

        composeRule.runOnIdle { state.value = state.value.copy(isPinging = emptySet(), isRefreshing = setOf(7L)) }
        composeRule.waitForIdle()
        ping.assertIsEnabled()
        refresh.assertIsNotEnabled()
        composeRule.runOnIdle { state.value = state.value.copy(isRefreshing = emptySet()) }
        composeRule.waitForIdle()
        ping.performScrollTo().performClick()
        refresh.performScrollTo().performClick()
        verify { viewModel.onPing() }
        verify { viewModel.onRefresh() }

        val restore = app.getString(R.string.singbox_restore_defaults_button)
        composeRule.onNodeWithTag("singbox_restore_defaults_button").performScrollTo().performClick()
        composeRule.onNodeWithText(app.getString(R.string.singbox_restore_defaults_confirm)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.singbox_cancel)).performClick()
        composeRule.onAllNodesWithText(app.getString(R.string.singbox_restore_defaults_confirm)).assertCountEquals(0)
        composeRule.onNodeWithTag("singbox_restore_defaults_button").performScrollTo().performClick()
        composeRule.onAllNodesWithText(restore).onLast().performClick()
        verify(exactly = 1) { viewModel.onRestoreDefaults() }
    }
}
