package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginefptn.FptnServer
import ru.ozero.enginefptn.FptnTokenData

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedEngineScreenNavigationComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun tokenRemovalClosesFptnPicker() {
        val servers = listOf(
            FptnServer("North", "north.example", 443, "north", "DE"),
            FptnServer("South", "south.example", 443, "south", "US"),
        )
        val saved = FptnSettingsUiState(
            savedToken = "fixture-token", tokenData = FptnTokenData(1, "fixture-user", "fixture-value", servers),
        )
        val state = MutableStateFlow(saved)
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { model.uiState } returns state
        compose.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }

        val noToken = RuntimeEnvironment.getApplication().getString(R.string.fptn_no_token)
        compose.checkFptnTokenRemoval(noToken) { hasToken ->
            compose.runOnIdle { state.value = if (hasToken) saved else FptnSettingsUiState() }
        }
        verify(exactly = 0) { model.onServerSelect(any()) }
        compose.selectFptnSouth()
        verify(exactly = 1) { model.onServerSelect("South") }
        compose.runOnIdle { state.value = saved.copy(selectedServerName = "South", autoSelect = false) }
        compose.onNodeWithTag("fptn_no_token", useUnmergedTree = true).assertTextContains("South")
    }

    @Test
    fun dedicatedGfVpnAdvancedPageDoesNotKeepMainActions() {
        val fixture = GfVpnSettingsNavigationFixture(dedicatedPage = true)
        compose.setContent { fixture.Content() }
        compose.checkGfVpnSettingsNavigation(dedicatedPage = true)
    }
}
