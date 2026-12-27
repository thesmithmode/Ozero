package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxConnectedChoicesComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun connectedChoicesUseTheProductionScreen() {
        lateinit var view: View
        val group = SubscriptionGroup(
            id = 8, name = "Fixture subscription", subscriptionUrl = "https://example.org/sub",
        )
        val profiles = listOf("Primary", "Berlin", "Tokyo", "Paris").mapIndexed { i, name ->
            ProxyProfile((i + 1).toLong(), group.id, name, byteArrayOf(), 0)
        }
        val screenState = MutableStateFlow(
            SingboxSettingsUiState(
                groups = listOf(group), allProfiles = profiles, groupProfiles = mapOf(group.id to profiles),
                expandedGroupId = group.id,
                selectedProfileId = 1, chainProfileIds = listOf(2, 3),
            ),
        )
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        every { model.state } returns screenState
        val chainModel = mockk<ByeDpiChainViewModel>(relaxed = true)
        every { chainModel.state } returns MutableStateFlow(ByeDpiChainState(available = true, idle = false))
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("connected-singbox")) {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
                }
            }
        }
        val viewport = compose.onNodeWithTag("connected-singbox")
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("singbox_bye_dpi_chain").assertIsNotEnabled()
        compose.onNodeWithTag("singbox_auto_mode_item").assertIsEnabled()
        compose.onNodeWithTag("singbox_chain_add").assertIsEnabled()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-chain-360.png") }
        compose.onNodeWithTag("android-singbox-chain-2-down").performClick()
        verify(exactly = 1) { model.onChainProfileMove(2, 1) }
        screenState.value = screenState.value.copy(chainProfileIds = listOf(3, 2))
        compose.onNodeWithTag("android-singbox-chain-3-remove").performClick()
        verify(exactly = 1) { model.onChainProfileRemove(3) }
        screenState.value = screenState.value.copy(chainProfileIds = listOf(2))
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_4").performClick()
        verify(exactly = 1) { model.onChainProfileAdd(profiles[3]) }
        screenState.value = screenState.value.copy(chainProfileIds = listOf(2, 4))
        compose.onNodeWithTag("singbox_auto_mode_item").performClick()
        verify(exactly = 1) { model.onSetAutoSelect(true) }
        screenState.value = screenState.value.copy(selectedProfileId = -1, isAutoSelectMode = true)
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-connected-chain-after-360.png") }
    }
}
