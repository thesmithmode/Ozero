package ru.ozero.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.mockk.every
import io.mockk.mockk
import java.io.File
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
import ru.ozero.app.ui.settings.engines.WarpEmptyActions
import ru.ozero.app.ui.settings.engines.WarpEmptyCard
import ru.ozero.app.ui.settings.engines.WarpEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueSettingsScreen
import ru.ozero.app.ui.settings.engines.WarpMasqueTransportSelector
import ru.ozero.app.ui.theme.OzeroTheme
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
            Column(Modifier.size(360.dp, 300.dp).testTag("warp_shared_viewport")) {
                WarpMasqueTransportSelector(
                    selected = selected.value,
                    warpLabel = "AmneziaWG",
                    masqueLabel = "MASQUE",
                    applyLabel = "Apply",
                    applyVisible = true,
                    applyEnabled = true,
                    onSelect = { selected.value = it },
                    onApply = {},
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                WarpEmptyCard("No profile", null) {
                    WarpEmptyActions("Generate", "Import", { generated++ }, {})
                }
            }
        }
        val viewport = rule.onNodeWithTag("warp_shared_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.translate(-bounds.left, -bounds.top)
                view.draw(canvas)
                val directory = File("build/reports/ui-screens")
                directory.mkdirs()
                directory.resolve("warp-shared-controls-360.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
        }
        rule.onNodeWithTag("warp_transport_awg").assertIsSelected()
        rule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        rule.onNodeWithTag("warp_transport_apply").assertIsEnabled()
        rule.onNodeWithTag("warp_generate_button").performClick()
        assertEquals(1, generated)
    }

    @Test
    fun combinedWarpSettingsScreenAt360Dp() {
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
        val bounds = screen.fetchSemanticsNode().boundsInRoot
        assertEquals(360.dp, screen.getUnclippedBoundsInRoot().right - screen.getUnclippedBoundsInRoot().left)
        rule.onNodeWithTag("warp_transport_apply").assertIsDisplayed().assertIsEnabled()
        rule.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.translate(-bounds.left, -bounds.top)
                view.draw(canvas)
                val directory = File("build/reports/ui-screens")
                directory.mkdirs()
                directory.resolve("warp-masque-settings-360.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
        }
        rule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        rule.onNodeWithText("WARP").assertIsDisplayed()
        rule.onNodeWithTag("warp_transport_apply").performClick()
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
