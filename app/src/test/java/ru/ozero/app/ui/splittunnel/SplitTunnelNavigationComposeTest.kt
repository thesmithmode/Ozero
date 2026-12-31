package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.shared.routingui.RoutingConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SplitTunnelNavigationComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi")
    fun routingNavigationTracksLoadingAndEditabilityAndBackReturnsToApps() {
        val content = SplitTunnelUiState.Content(SplitTunnelMode.ALL, "", emptyList(), 0)
        val state = MutableStateFlow<SplitTunnelUiState>(content)
        val policy = MutableStateFlow(AndroidRoutingPolicyState(config = RoutingConfig(), loaded = true))
        val apps = MutableStateFlow<List<InstalledApp>?>(null)
        val viewModel = mockk<SplitTunnelViewModel>(relaxed = true)
        every { viewModel.uiState } returns state
        every { viewModel.routingPolicy } returns policy
        every { viewModel.routingApps } returns apps
        var backs = 0
        compose.setContent {
            OzeroTheme { SplitTunnelScreen(onBack = { backs++ }, viewModel = viewModel) }
        }

        compose.onNodeWithText("Routing rules and DNS").performClick()
        compose.onNodeWithTag("android_routing_policy").assertExists()
        compose.runOnIdle { state.value = SplitTunnelUiState.Loading }
        compose.onNodeWithTag("android_routing_add").assertIsNotEnabled()
        compose.runOnIdle {
            apps.value = listOf(InstalledApp("org.example.app", "App", isSystem = false))
            state.value = content.copy(editable = false)
        }
        compose.onNodeWithTag("android_routing_add").assertIsNotEnabled()
        compose.runOnIdle { state.value = content }
        compose.onNodeWithTag("android_routing_add").performScrollTo().performClick()
        compose.onNodeWithTag("routing_group_editor").assertExists()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag(SplitTunnelTestTags.SCREEN).assertExists()
        compose.onNodeWithTag("android_routing_policy").assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(1, backs) }
    }
}
