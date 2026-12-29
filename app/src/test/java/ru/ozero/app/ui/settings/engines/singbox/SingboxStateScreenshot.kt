package ru.ozero.app.ui.settings.engines.singbox

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule
import java.io.File
import kotlin.math.roundToInt
import ru.ozero.app.ui.saveComparisonScreenshot

/** Saves the complete popup or dialog root at its native size. */
@OptIn(InternalComposeUiApi::class)
internal fun saveSingboxStateScreenshot(rule: ComposeTestRule, node: SemanticsNodeInteraction, name: String) {
    node.assertIsDisplayed()
    val semantics = node.fetchSemanticsNode()
    val view = (semantics.root as ViewRootForTest).view
    val bounds = semantics.boundsInRoot
    val left = bounds.left.roundToInt()
    val top = bounds.top.roundToInt()
    val width = bounds.width.roundToInt()
    val height = bounds.height.roundToInt()
    check(view.isAttachedToWindow && width > 0 && height > 0)
    check(left >= 0 && top >= 0 && left + width <= view.width && top + height <= view.height)
    val roundedBounds = Rect(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat())
    File("build/reports/ui-screens/singbox-windows").mkdirs()
    rule.runOnIdle {
        saveComparisonScreenshot(view, roundedBounds, "singbox-windows/$name-${width}x${height}.png")
    }
}
