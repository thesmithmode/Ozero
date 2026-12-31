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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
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
        compose.onNodeWithTag("singbox_chain_viewport").assertIsDisplayed()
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
        every { model.onSetExcludedCountries(any(), any()) } answers { kotlinx.coroutines.CompletableDeferred(true) }
        val chainModel = mockk<ByeDpiChainViewModel>(relaxed = true)
        val chainState = MutableStateFlow(ByeDpiChainState(available = true, idle = true))
        val advanced = mutableStateOf(false)
        every { chainModel.state } returns chainState
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("singbox_android_screen")) {
                    if (advanced.value) {
                        SingboxAdvancedSettingsScreen(onBack = { advanced.value = false }, viewModel = model)
                    } else {
                        SingboxEngineSettingsScreen(
                            onBack = {}, onOpenAdvanced = { advanced.value = true },
                            viewModel = model, chainViewModel = chainModel,
                        )
                    }
                }
            }
        }
        val viewport = compose.onNodeWithTag("singbox_android_screen").assertIsDisplayed()
        compose.onNodeWithText("Sing-box").assertIsDisplayed()
        compose.onNodeWithText(
            "Connects to the server with lowest ping, switches automatically when latency degrades",
        ).assertDoesNotExist()
        compose.onNodeWithText("Sing-box → ByeDPI").assertIsDisplayed()
        compose.onNodeWithText("Fixture subscription").assertIsDisplayed()
        compose.onNodeWithTag("singbox_auto_mode_item").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-screen-360.png") }
        checkAndroidChainInitialState(bounds)
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-scrolled-360.png") }
        checkMissingChain(screenState, state, bounds)
        checkPinnedProfile(screenState, state, profiles, model)
        checkMissingPinnedProfile(screenState, state, model)
        checkExcludedCountry(screenState, state, group, model)
        screenState.value = state
        compose.onNodeWithTag("singbox_bye_dpi_chain").performClick()
        verify(exactly = 1) { chainModel.setEnabled(true) }
        chainState.value = chainState.value.copy(enabled = true)
        compose.waitForIdle()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-chain-enabled-360.png") }
        compose.selectAutomaticGroup(group.id.toString(), profiles.first().id.toString())
        verify(exactly = 1) { model.onPinProfile(profiles.first()) }
        verify(exactly = 1) { model.onSelectAutoGroup(group.id) }
        verify(exactly = 0) { model.onProfileSelect(any()) }
        screenState.value = state.copy(selectedProfileId = -1L, autoGroupId = group.id, isAutoSelectMode = true)
        compose.checkAutomaticGroup(group.id.toString())
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-group-auto-360.png") }
        screenState.value = state.copy(selectedProfileId = -1L, autoGroupId = null, isAutoSelectMode = true)
        compose.onNodeWithTag("singbox_auto_mode_item").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithTag("singbox_auto_mode_item").performClick()
        verify(exactly = 1) { model.onSetAutoSelect(true) }
    }

    private fun checkAndroidChainInitialState(bounds: Rect) {
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("chain")
        compose.onNode(hasText("Berlin") and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithTag("android-singbox-chain-2-down").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("subscription:8")
        compose.onNodeWithText("Primary").assertIsSelected()
        compose.onNode(hasText("Berlin") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithTag("singbox-profile-menu-2").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("chain")
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-toolbar-check-360.png") }
        compose.checkSingboxToolbar()
    }

    private fun checkMissingChain(
        screenState: MutableStateFlow<SingboxSettingsUiState>,
        state: SingboxSettingsUiState,
        bounds: Rect,
    ) {
        screenState.value =
            state.copy(chainProfileIds = listOf(99, 2, 3), unavailableChainNames = mapOf(99L to "Paris"))
        compose.onNodeWithText("Paris").assertIsDisplayed()
        compose.onNodeWithTag("android-singbox-chain-99-down").assertIsNotEnabled()
        compose.onNodeWithTag("android-singbox-chain-99-remove").assertIsDisplayed()
        compose.onNode(hasText("Berlin") and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithTag("android-singbox-chain-2-down").assertIsNotEnabled()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "singbox-missing-chain-360.png") }
    }

    private fun checkPinnedProfile(
        screenState: MutableStateFlow<SingboxSettingsUiState>,
        state: SingboxSettingsUiState,
        profiles: List<ProxyProfile>,
        model: SingboxEngineSettingsViewModel,
    ) {
        screenState.value = state.copy(pinnedProfileId = 1, pinnedProfile = profiles.first())
        compose.onNodeWithTag("singbox-profile-menu-1").assertIsDisplayed().performClick()
        val unpin = compose.onNode(hasText("Unpin") and hasClickAction()).assertIsDisplayed()
        saveSingboxStateScreenshot(compose, compose.onNode(isPopup()), "pinned-menu")
        unpin.performClick()
        verify(exactly = 1) { model.onUnpinProfile(1) }
    }

    private fun checkMissingPinnedProfile(
        screenState: MutableStateFlow<SingboxSettingsUiState>,
        state: SingboxSettingsUiState,
        model: SingboxEngineSettingsViewModel,
    ) {
        screenState.value = state.copy(selectedProfileId = 99, pinnedProfileId = 99, pinnedProfile = null)
        compose.onNodeWithTag("singbox_advanced_settings_button").performClick()
        compose.onNodeWithTag("singbox_advanced_more_button").performClick()
        val missingUnpin = compose.onNode(hasText("Unpin") and hasClickAction()).assertIsDisplayed()
        saveSingboxStateScreenshot(compose, compose.onNode(isPopup()), "missing-pin-menu")
        missingUnpin.performClick()
        verify(exactly = 1) { model.onUnpinProfile(99) }
        compose.onNodeWithTag("singbox_advanced_back").performClick()
    }

    private fun checkExcludedCountry(
        screenState: MutableStateFlow<SingboxSettingsUiState>,
        state: SingboxSettingsUiState,
        group: SubscriptionGroup,
        model: SingboxEngineSettingsViewModel,
    ) {
        screenState.value = state.copy(excludedCountriesByGroup = mapOf(group.id to setOf("DE")))
        compose.onNodeWithTag("singbox-group-menu-8").assertIsDisplayed().performClick()
        compose.onNodeWithText("Exclude countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().assertIsDisplayed()
        compose.onNodeWithText("Save").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        saveSingboxStateScreenshot(compose, compose.onNode(isDialog()), "country-excluded-dialog")
        compose.onNodeWithText("Cancel").performClick()
        verify(exactly = 0) { model.onSetExcludedCountries(any(), any()) }
        compose.onNodeWithTag("singbox-group-menu-8").performClick()
        compose.onNodeWithText("Exclude countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        verify(exactly = 1) { model.onSetExcludedCountries(group.id, setOf("DE")) }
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
