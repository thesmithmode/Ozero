package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SplitTunnelNavigationComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi")
    fun resetAndConfirmedPresetReachTheViewModelAsSeparateActions() {
        val content = SplitTunnelUiState.Content(SplitTunnelMode.ALL, "", emptyList(), 0)
        val policy = MutableStateFlow(AndroidRoutingPolicyState(loaded = true))
        val viewModel = mockk<SplitTunnelViewModel>(relaxed = true)
        every { viewModel.uiState } returns MutableStateFlow<SplitTunnelUiState>(content)
        every { viewModel.routingPolicy } returns policy
        every { viewModel.routingApps } returns MutableStateFlow<List<InstalledApp>?>(emptyList())
        compose.setContent {
            OzeroTheme { SplitTunnelScreen(onBack = {}, viewModel = viewModel) }
        }
        compose.onNodeWithText("Routing rules and DNS").performClick()
        compose.onNodeWithText("Reset saved rules").performScrollTo().performClick()
        verify(exactly = 1) { viewModel.resetRoutingPolicy() }
        val recovered = RoutingConfig(privateDirect = false, dnsProvider = DnsProvider.QUAD9)
        compose.runOnIdle { policy.value = AndroidRoutingPolicyState(config = recovered, loaded = true) }
        compose.onNodeWithTag("routing_preset_full").performScrollTo().performClick()
        verify(exactly = 0) { viewModel.onRoutingConfigChange(any()) }
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.onNodeWithTag("routing_preset_dialog").assertDoesNotExist()
        verify(exactly = 1) { viewModel.onRoutingConfigChange(recovered.copy(privateDirect = true)) }
    }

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
        compose.runOnIdle { assertEquals(0, backs) }
        compose.onNodeWithText("Routing rules and DNS").performClick()
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag(SplitTunnelTestTags.SCREEN).assertExists()
        compose.runOnIdle { assertEquals(0, backs) }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(1, backs) }
    }
}
