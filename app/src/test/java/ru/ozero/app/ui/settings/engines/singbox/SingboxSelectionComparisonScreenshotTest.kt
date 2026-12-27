package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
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
import org.robolectric.shadows.ShadowDialog
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.settings.engines.SingboxChainComparisonFixture
import ru.ozero.app.ui.settings.engines.SingboxConfirmDialog
import ru.ozero.app.ui.settings.engines.SingboxSelectionComparisonFixture
import ru.ozero.app.ui.settings.engines.SingboxSubscriptionFieldsComparisonFixture
import ru.ozero.app.ui.settings.engines.checkAutomaticGroup
import ru.ozero.app.ui.settings.engines.checkSingboxToolbar
import ru.ozero.app.ui.settings.engines.selectAutomaticGroup
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxSelectionComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun sharedConfirmationAt360Dp() {
        var confirmed = 0
        var dismissed = 0
        compose.setContent {
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp)) {
                    SingboxConfirmDialog(
                        title = "Remove subscription?",
                        message = "The source and its saved servers will be removed.",
                        confirmLabel = "Remove",
                        cancelLabel = "Cancel",
                        onConfirm = { confirmed++ },
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        compose.onNodeWithText("Remove subscription?").assertIsDisplayed()
        compose.runOnIdle {
            val decor = checkNotNull(ShadowDialog.getLatestDialog()?.window?.decorView)
            check(decor.width > 0 && decor.height > 0)
            saveComparisonScreenshot(
                decor,
                Rect(0f, 0f, decor.width.toFloat(), decor.height.toFloat()),
                "singbox-confirm-dialog-360.png",
            )
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(1, dismissed)
            assertEquals(0, confirmed)
        }
        compose.onNodeWithText("Remove").performClick()
        compose.runOnIdle { assertEquals(1, confirmed) }
    }

    @Test
    fun sharedSubscriptionFieldsAt360Dp() {
        val name = mutableStateOf("")
        val url = mutableStateOf("")
        compose.setContent {
            view = LocalView.current
            SingboxSubscriptionFieldsComparisonFixture(name, url)
        }
        val viewport = compose.onNodeWithTag("singbox_fields_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-subscription-fields-360.png") }
        compose.onNodeWithTag("singbox_fixture_name").performTextInput("Example")
        compose.onNodeWithTag("singbox_fixture_url").performTextInput("https://example.org/sub")
        compose.runOnIdle {
            assertEquals("Example", name.value)
            assertEquals("https://example.org/sub", url.value)
        }
    }

    @Test
    fun sharedChainAt360Dp() {
        val order = mutableStateOf(listOf("Berlin", "Tokyo"))
        compose.setContent {
            view = LocalView.current
            SingboxChainComparisonFixture(order)
        }
        val viewport = compose.onNodeWithTag("singbox_chain_viewport").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-chain-360.png") }
        compose.onNodeWithTag("chain-Berlin-down").performClick()
        assertEquals(listOf("Tokyo", "Berlin"), order.value)
    }

    @Test
    @Config(qualifiers = "en-w360dp-h720dp-mdpi")
    fun actualAndroidScreenWithChainAt360Dp() {
        val group = SubscriptionGroup(
            id = 8, name = "Fixture subscription", subscriptionUrl = "https://example.org/sub",
        )
        val profiles = listOf("Primary", "Berlin", "Tokyo").mapIndexed { index, name ->
            ProxyProfile((index + 1).toLong(), group.id, name, byteArrayOf(), 0)
        }
        val state = SingboxSettingsUiState(
            groups = listOf(group),
            allProfiles = profiles,
            groupProfiles = mapOf(group.id to profiles),
            expandedGroupId = group.id,
            selectedProfileId = 1,
            chainProfileIds = listOf(2, 3),
        )
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val screenState = MutableStateFlow(state)
        every { model.state } returns screenState
        val chainModel = mockk<ByeDpiChainViewModel>(relaxed = true)
        val chainState = MutableStateFlow(ByeDpiChainState(available = true, idle = true))
        every { chainModel.state } returns chainState
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("singbox_android_screen")) {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
                }
            }
        }
        val viewport = compose.onNodeWithTag("singbox_android_screen").assertIsDisplayed()
        compose.onNodeWithText("Sing-box").assertIsDisplayed()
        compose.onNodeWithText("Sing-box → ByeDPI").assertIsDisplayed()
        compose.onNodeWithText("Fixture subscription").assertIsDisplayed()
        compose.onAllNodesWithText("Berlin").assertCountEquals(2)
        compose.onAllNodesWithText("Berlin")[0].assertIsDisplayed()
        compose.onAllNodesWithText("Berlin")[1].assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.checkSingboxToolbar()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-screen-360.png") }
        compose.onNodeWithTag("singbox_bye_dpi_chain").performClick()
        verify(exactly = 1) { chainModel.setEnabled(true) }
        chainState.value = chainState.value.copy(enabled = true)
        compose.waitForIdle()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-chain-enabled-360.png") }
        compose.selectAutomaticGroup(group.id.toString())
        verify(exactly = 1) { model.onPinProfile(profiles.first()) }
        verify(exactly = 1) { model.onSelectAutoGroup(group.id) }
        verify(exactly = 0) { model.onProfileSelect(any()) }
        screenState.value = state.copy(selectedProfileId = -1L, autoGroupId = group.id, isAutoSelectMode = true)
        compose.checkAutomaticGroup(group.id.toString())
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-group-auto-360.png") }
        screenState.value = SingboxSettingsUiState(isAutoSelectMode = true)
        compose.onNodeWithTag("singbox_auto_mode_item").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithTag("singbox_more_button").performClick()
        compose.onNodeWithTag("singbox-menu-auto").performClick()
        verify(exactly = 1) { model.onSetAutoSelect(true) }
    }

    @Test
    fun sharedSelectionAt360Dp() {
        val automatic = mutableStateOf(true)
        compose.setContent {
            view = LocalView.current
            Box(Modifier.size(360.dp, 600.dp).testTag("singbox_comparison_viewport")) {
                SingboxSelectionComparisonFixture(automatic.value) { automatic.value = it }
            }
        }
        val viewport = compose.onNodeWithTag("singbox_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-selection-360.png") }
        compose.onNodeWithText("sing-box chain").assertIsDisplayed()
        compose.onNodeWithText("No chain configured").assertIsDisplayed()
        compose.onNodeWithTag("comparison_auto").assertIsSelected()
        compose.onNodeWithTag("comparison_profile").performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(false, automatic.value) }
        compose.onNodeWithTag("comparison_sort").performClick().assertIsSelected()
        compose.onNodeWithTag("comparison_subscription").performClick()
        compose.onNodeWithTag("comparison_profile").assertDoesNotExist()
    }
}
