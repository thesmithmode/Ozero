package ru.ozero.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.settings.SettingsUiState
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.settings.engines.MasqueSettingsUiState
import ru.ozero.app.ui.settings.engines.MasqueSettingsViewModel
import ru.ozero.app.ui.settings.engines.WarpEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueSettingsScreen
import ru.ozero.app.ui.settings.engines.fptnCountryFlag
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginewarp.WarpSettingsUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedUiContractTest {
    @get:Rule
    val rule = createComposeRule()

    private val checks = SharedUiChecks(rule) { rule.setContent(it) }

    @Test
    fun homeControlsAtPhoneWidth() = SharedHomeControlsChecks(rule) { rule.setContent(it) }.controlsAtPhoneWidth()

    @Test
    fun compactHomeStatusChanges() = SharedHomeControlsChecks(rule) { rule.setContent(it) }
        .homeStatusChanges(true) { action -> rule.runOnIdle { action() } }

    @Test
    fun regularHomeStatusChanges() = SharedHomeControlsChecks(rule) { rule.setContent(it) }
        .homeStatusChanges(false) { action -> rule.runOnIdle { action() } }

    @Test
    fun regularHomeSpacingWithoutGapContent() =
        SharedHomeControlsChecks(rule) { rule.setContent(it) }.regularHomeSpacing(false)

    @Test
    fun regularHomeSpacingWithGapContent() =
        SharedHomeControlsChecks(rule) { rule.setContent(it) }.regularHomeSpacing(true)

    @Test
    fun settingsChoices() = SharedSettingsChoicesChecks(rule) { rule.setContent(it) }
        .choices { action -> rule.runOnIdle { action() } }

    @Test
    fun neutralAndDisabledDisc() = SharedHomeControlsChecks(rule) { rule.setContent(it) }
        .neutralAndDisabledDisc { action -> rule.runOnIdle { action() } }

    @Test
    fun settingsRows() = checks.settingsRows()

    @Test
    fun trafficPeriods() = checks.trafficPeriods()

    @Test
    fun exitNode() = checks.exitNode()

    @Test
    fun aboutChannel() = checks.aboutChannel()

    @Test
    fun operaSelection() = checks.operaSelection()

    @Test
    fun tokenDraft() = checks.tokenDraft()

    @Test
    fun warpMasqueSelectionAndEmptyActions() = checks.warpMasqueSelectionAndEmptyActions()

    @Test
    fun sharedWarpMasqueControlsAt360Dp() {
        lateinit var view: View
        val selected = mutableStateOf(WarpMasqueChoice.WARP)
        var generated = 0
        rule.setContent {
            view = LocalView.current
            WarpControlsComparisonFixture(selected) { generated++ }
        }
        val viewport = rule.onNodeWithTag("warp_shared_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-shared-controls-360.png") }
        rule.onNodeWithTag("warp_transport_awg").assertIsSelected()
        rule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        rule.onNodeWithTag("warp_transport_apply").assertIsEnabled()
        rule.onNodeWithTag("warp_generate_button").performClick()
        assertEquals(1, generated)
    }

    @Test
    fun fptnCountryCodesUseSharedFlags() {
        assertEquals("🇩🇪", fptnCountryFlag("de"))
        assertEquals("", fptnCountryFlag(null))
        assertEquals("", fptnCountryFlag("1!"))
    }

    @Test
    fun sharedFptnServerChoicesAt360Dp() {
        lateinit var view: View
        val selected = mutableStateOf("Automatic")
        rule.setContent {
            view = LocalView.current
            FptnServersComparisonFixture(selected)
        }
        val viewport = rule.onNodeWithTag("fptn_servers_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "fptn-servers-shared-360.png") }
        rule.onNodeWithTag("fptn_server_auto").assertIsSelected()
        rule.onNodeWithTag("fptn_fixture_South").performClick().assertIsSelected()
        assertEquals("South", selected.value)
    }

    @Test
    fun fptnServerChoicesRemainKeyedAndScrollable() {
        val selected = mutableStateOf("Automatic")
        val names = mutableStateOf((1..20).map { "Server $it" })
        rule.setContent { FptnServersComparisonFixture(selected, names.value) }
        rule.onNodeWithTag("fptn_fixture_Server 20").performScrollTo().performClick().assertIsSelected()
        rule.runOnIdle { names.value = names.value.reversed() }
        rule.onNodeWithTag("fptn_fixture_Server 20").performScrollTo().assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-w360dp-h720dp-mdpi")
    fun combinedWarpSettingsScreenAt360Dp() = combinedWarpSettings(false)

    @Test
    @Config(qualifiers = "ru-w360dp-h640dp-mdpi")
    fun warpAndMasqueProductionAt360Dp() = combinedWarpSettings(true)

    private fun combinedWarpSettings(russian: Boolean) {
        lateinit var view: View
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
        every { masque.state } returns MutableStateFlow(MasqueSettingsUiState(loaded = true))
        val settings = mockk<SettingsViewModel>(relaxed = true)
        every { settings.uiState } returns MutableStateFlow(SettingsUiState.Content(SettingsModel()))

        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                WarpMasqueSettingsScreen(
                    onBack = {},
                    warpViewModel = warp,
                    masqueViewModel = masque,
                    settingsViewModel = settings,
                )
            }
        }

        val screen = rule.onNodeWithTag("warp_settings").assertIsDisplayed()
        val root = rule.onRoot()
        val viewport = root.getUnclippedBoundsInRoot()
        assertEquals(if (russian) 640.dp else 720.dp, viewport.bottom - viewport.top)
        val bounds = root.fetchSemanticsNode().boundsInRoot
        if (russian) {
            rule.onNodeWithText("Конфиг не сгенерирован").assertIsDisplayed()
            rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-production-360.png") }
        }
        assertEquals(360.dp, screen.getUnclippedBoundsInRoot().right - screen.getUnclippedBoundsInRoot().left)
        rule.onNodeWithTag("warp_transport_apply").assertIsDisplayed().assertIsNotEnabled()
        rule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        rule.onNodeWithTag("warp_transport_apply").assertIsEnabled()
        verify(exactly = 0) { settings.onWarpTransportSelect(any()) }
        verify(exactly = 0) { masque.register() }
        verify(exactly = 0) { warp.onGenerate() }
        rule.onNodeWithTag("warp_settings").assertDoesNotExist()
        rule.onNodeWithText(if (russian) "Профиль не зарегистрирован" else "No registered profile").assertIsDisplayed()
        val pill = rule.onNodeWithTag("warp_transport_awg").getUnclippedBoundsInRoot()
        val apply = rule.onNodeWithTag("warp_transport_apply").getUnclippedBoundsInRoot()
        assertTrue(apply.top >= pill.bottom && apply.top - pill.bottom <= 24.dp)
        val file = if (russian) "masque-preview-production-360.png" else "warp-masque-settings-360.png"
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, file) }
        rule.onNodeWithTag("warp_transport_awg").assertIsDisplayed()
        rule.onNodeWithTag("warp_transport_apply").performClick()
        verify(exactly = 1) { settings.onWarpTransportSelect(EngineId.MASQUE) }
    }

    @Test
    fun masqueConsent() = checks.masqueConsent()

    @Test
    fun lockedSettings() = checks.lockedSettings()

    @Test
    fun fixedPeriods() = checks.fixedPeriods()

    @Test
    fun masqueCancel() = checks.masqueCancel()

    @Test
    fun operaSaveError() = checks.operaSaveError()

    @Test
    fun priorityMoves() = checks.priorityMoves()

    @Test
    fun trafficResize() {
        lateinit var view: View
        SharedUiChecks(rule) {
            rule.setContent {
                view = LocalView.current
                it()
            }
        }.trafficResize {
            rule.runOnIdle {
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(bitmap))
                    assertNotEquals(bitmap.getPixel(10, 10), bitmap.getPixel(10, view.height / 2))
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }
}
