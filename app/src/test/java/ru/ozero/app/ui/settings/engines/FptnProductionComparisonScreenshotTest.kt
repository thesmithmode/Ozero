package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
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
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginefptn.FptnServer
import ru.ozero.enginefptn.FptnTokenData

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FptnProductionComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun serverPickerUsesProductionRouteAndActions() {
        lateinit var view: View
        val servers = listOf(
            FptnServer("North", "north.example", 443, "north", "DE"),
            FptnServer("South", "south.example", 443, "south", "US"),
        )
        val state = MutableStateFlow(
            FptnSettingsUiState(
                savedToken = "token", tokenData = FptnTokenData(1, "user", "password", servers), autoSelect = true,
            ),
        )
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { model.uiState } returns state
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("fptn-production-route")) {
                    FptnEngineSettingsScreen(onBack = {}, viewModel = model)
                }
            }
        }
        val bounds = compose.onNodeWithTag("fptn-production-route").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("fptn_server_list").performScrollTo()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "fptn-servers-shared-360.png") }
        compose.onNodeWithTag("fptn_server_list").performClick()
        compose.onNodeWithTag("fptn_server_auto").assertIsSelected()
        compose.onNodeWithTag("fptn_server_South").assertIsNotSelected()
        compose.onNodeWithTag("fptn_server_South").performClick()
        verify(exactly = 1) { model.onServerSelect("South") }
        state.value = state.value.copy(selectedServerName = "South", autoSelect = false)
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "fptn-production-south-360.png") }
        compose.onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_server_South").assertIsSelected()
        compose.onNodeWithTag("fptn_server_auto").assertIsNotSelected()
        compose.onNodeWithTag("fptn_server_auto").performClick()
        verify(exactly = 1) { model.onAutoSelect() }
    }
}
