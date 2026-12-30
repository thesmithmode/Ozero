package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.SettingsUiState
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginewarp.WarpSettingsUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpMasqueNavigationComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun initialMasqueWaitsForProfileLoadAndFollowsTheSavedEngineWhenSettingsArrive() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
        val settings = mockk<SettingsViewModel>(relaxed = true)
        val saved = MutableStateFlow<SettingsUiState>(SettingsUiState.Loading)
        val masqueState = MutableStateFlow(MasqueSettingsUiState())
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        every { masque.state } returns masqueState
        every { settings.uiState } returns saved
        compose.setContent {
            OzeroTheme {
                WarpMasqueSettingsScreen(
                    onBack = {}, initialMasque = true, warpViewModel = warp,
                    masqueViewModel = masque, settingsViewModel = settings,
                )
            }
        }

        compose.onNodeWithTag("warp_transport_masque").assertIsSelected()
        compose.onNodeWithText(app.getString(R.string.masque_register)).assertIsNotEnabled()
        compose.runOnIdle { masqueState.value = MasqueSettingsUiState(loaded = true, busy = true) }
        compose.onNodeWithText(app.getString(R.string.masque_working)).assertExists()
        compose.onNodeWithText(app.getString(R.string.masque_register)).assertIsNotEnabled()
        compose.runOnIdle { saved.value = SettingsUiState.Content(SettingsModel(manualEngine = EngineId.WARP)) }
        compose.onNodeWithTag("warp_transport_awg").assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        verify(exactly = 0) { settings.onManualEngineSelect(any()) }
        verify(exactly = 0) { masque.register() }
    }

    @Test
    fun applyUpdatesSavedTransportAndBackDiscardsTheNextUnappliedChoice() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
        val settings = mockk<SettingsViewModel>(relaxed = true)
        val initial = SettingsUiState.Content(SettingsModel(manualEngine = EngineId.WARP))
        val saved = MutableStateFlow<SettingsUiState>(initial)
        val warpState = MutableStateFlow(WarpSettingsUiState())
        val masqueState = MutableStateFlow(MasqueSettingsUiState(loaded = true, registered = true))
        every { warp.uiState } returns warpState
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        every { masque.state } returns masqueState
        every { settings.uiState } returns saved
        every { settings.onWarpTransportSelect(any()) } answers {
            saved.value =
                SettingsUiState.Content(SettingsModel(manualEngine = EngineId.WARP, warpTransport = firstArg()))
        }
        var screenVisible by mutableStateOf(true)
        compose.setContent {
            OzeroTheme {
                if (screenVisible) {
                    WarpMasqueSettingsScreen(
                        onBack = { screenVisible = false },
                        warpViewModel = warp,
                        masqueViewModel = masque,
                        settingsViewModel = settings,
                    )
                } else {
                    TextButton(onClick = { screenVisible = true }) { Text("Reopen") }
                }
            }
        }

        compose.onNodeWithTag("warp_transport_awg").assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        compose.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        verify(exactly = 0) { settings.onManualEngineSelect(any()) }
        compose.onNodeWithTag("warp_transport_apply").performClick()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        verify(exactly = 1) { settings.onWarpTransportSelect(EngineId.MASQUE) }

        compose.onNodeWithTag("warp_transport_awg").performClick().assertIsSelected()
        compose.onNodeWithContentDescription(app.getString(R.string.settings_back)).performClick()
        compose.onNodeWithText("Reopen").performClick()
        compose.onNodeWithTag("warp_transport_masque").assertIsSelected()
        compose.onNodeWithText(app.getString(R.string.masque_registered)).assertExists()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(EngineId.WARP, (saved.value as SettingsUiState.Content).model.manualEngine)
            assertEquals(EngineId.MASQUE, (saved.value as SettingsUiState.Content).model.warpTransport)
            assertEquals(WarpSettingsUiState(), warpState.value)
            assertEquals(MasqueSettingsUiState(loaded = true, registered = true), masqueState.value)
        }
        verify(exactly = 0) { settings.onManualEngineSelect(EngineId.WARP) }
        verify(exactly = 0) { masque.clear() }
    }
}
