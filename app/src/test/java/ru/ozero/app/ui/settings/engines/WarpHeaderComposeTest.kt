package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpSettingsUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpHeaderComposeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun suppliedHeaderRemainsVisibleDuringRegistrationAndCancellation() {
        val model = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(WarpSettingsUiState())
        every { model.uiState } returns state
        every { model.cooldownRemainingMs } returns MutableStateFlow(0L)
        compose.setContent {
            OzeroTheme {
                WarpEngineSettingsScreen(
                    onBack = {},
                    viewModel = model,
                    contentHeader = { Text("Profile header") },
                )
            }
        }
        compose.onNodeWithText("Profile header").assertIsDisplayed()
        compose.onNodeWithTag("warp_generate_button").performClick()
        verify(exactly = 1) { model.onGenerate() }
        compose.runOnIdle { state.value = WarpSettingsUiState(isRegistering = true) }
        compose.onNodeWithText("Profile header").assertIsDisplayed()
        compose.onNodeWithTag("warp_cancel_button").performClick()
        verify(exactly = 1) { model.onCancelGenerate() }
    }
}
