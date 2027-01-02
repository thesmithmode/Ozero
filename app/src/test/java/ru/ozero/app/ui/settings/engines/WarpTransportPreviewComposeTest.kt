package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpSettingsUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpTransportPreviewComposeTest {
    @get:Rule val compose = createComposeRule()

    private val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
    private val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
    private val saved = mutableStateOf(WarpMasqueChoice.WARP)
    private val allowed = mutableStateOf(true)
    private val error = mutableStateOf<String?>(null)
    private val applied = mutableListOf<WarpMasqueChoice>()

    private fun render() {
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        every { masque.state } returns MutableStateFlow(MasqueSettingsUiState(loaded = true))
        compose.setContent {
            OzeroTheme {
                WarpMasqueSettingsContent(
                    savedChoice = saved.value,
                    applyLabel = "Apply",
                    applyAllowed = allowed.value,
                    onApply = { applied += it },
                    warp = androidWarpProfile({}, warp),
                    masque = androidMasqueProfile({}, masque, R.string.settings_warp_title),
                    saveError = error.value,
                )
            }
        }
    }

    @Test
    fun switchingPreviewsAndReturningToSavedChoiceDoesNotStartOrApplyAnything() {
        render()
        compose.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsEnabled()
        compose.onNodeWithTag("warp_transport_awg").performClick().assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<WarpMasqueChoice>(), applied) }
        verify(exactly = 0) { warp.onGenerate() }
        verify(exactly = 0) { masque.register() }
        verify(exactly = 0) { masque.clear() }
    }

    @Test
    fun unavailableApplyBecomesRetryableAfterFailureWithoutLosingPreview() {
        allowed.value = false
        render()
        compose.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        compose.runOnIdle { allowed.value = true }
        compose.onNodeWithTag("warp_transport_apply").assertIsEnabled().performClick()
        compose.runOnIdle { error.value = "Save failed" }
        compose.onNodeWithText("Save failed").assertExists()
        compose.onNodeWithTag("warp_transport_masque").assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(WarpMasqueChoice.MASQUE, WarpMasqueChoice.MASQUE), applied)
            error.value = null
            saved.value = WarpMasqueChoice.MASQUE
        }
        compose.onNodeWithText("Save failed").assertDoesNotExist()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
    }

    @Test
    fun externalSavedTransportReplacesUnappliedPreviewWithoutWriting() {
        render()
        compose.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        compose.runOnIdle { saved.value = WarpMasqueChoice.MASQUE }
        compose.onNodeWithTag("warp_transport_masque").assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        compose.runOnIdle { saved.value = WarpMasqueChoice.WARP }
        compose.onNodeWithTag("warp_transport_awg").assertIsSelected()
        compose.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<WarpMasqueChoice>(), applied) }
    }
}
