package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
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
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.enginefptn.FptnServer
import ru.ozero.enginefptn.FptnTokenData

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FptnLiveSettingsComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun openServerPickerUsesReplacementTokenServers() {
        val north = FptnServer("North", "north.example", 443, "north", "DE")
        val south = FptnServer("South", "south.example", 443, "south", "US")
        val state = MutableStateFlow(
            FptnSettingsUiState(savedToken = "first", tokenData = FptnTokenData(1, "user", "password", listOf(north))),
        )
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns state
        }
        compose.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }

        compose.onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_server_North").assertExists()
        compose.runOnIdle {
            state.value = state.value.copy(
                savedToken = "second",
                tokenData = FptnTokenData(1, "user", "password", listOf(south)),
            )
        }
        compose.onNodeWithTag("fptn_server_North").assertDoesNotExist()
        compose.onNodeWithTag("fptn_server_South").performClick()
        verify(exactly = 0) { model.onServerSelect("North") }
        verify(exactly = 1) { model.onServerSelect("South") }
        compose.onNodeWithTag("fptn_server_South").assertDoesNotExist()
    }

    @Test
    fun sniDraftSurvivesTemporaryMethodChangeAndSavesTrimmed() {
        val state = MutableStateFlow(
            FptnSettingsUiState(bypassMethod = FptnBypassMethod.SNI, sniDomain = "old.example"),
        )
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns state
        }
        compose.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }

        compose.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_sni_field").performScrollTo().performTextReplacement("  next.example  ")
        compose.runOnIdle { state.value = state.value.copy(bypassMethod = FptnBypassMethod.OBFUSCATION) }
        compose.onNodeWithTag("fptn_sni_field").assertDoesNotExist()
        verify(exactly = 0) { model.onSniDomainChange(any()) }
        compose.runOnIdle { state.value = state.value.copy(bypassMethod = FptnBypassMethod.SNI) }
        compose.onNodeWithTag("fptn_sni_field").performScrollTo().assertTextContains("  next.example  ")
        compose.onNodeWithTag("fptn_sni_save").performScrollTo().performClick()
        verify(exactly = 1) { model.onSniDomainChange("next.example") }
    }
}
