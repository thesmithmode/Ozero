package ru.ozero.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
