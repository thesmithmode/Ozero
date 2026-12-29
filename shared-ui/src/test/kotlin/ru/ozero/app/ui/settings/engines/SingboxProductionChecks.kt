package ru.ozero.app.ui.settings.engines

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import kotlin.test.assertTrue

internal fun SemanticsNodeInteractionsProvider.checkSingboxToolbar() {
    val controls = listOf("back", "add", "ping_all", "refresh_all", "advanced_settings")
    var end = 0.dp
    for (control in controls) {
        val button = onNodeWithTag("singbox_${control}_button").assertIsDisplayed().assertIsEnabled()
        val bounds = button.getUnclippedBoundsInRoot()
        assertTrue(bounds.left >= end && bounds.right <= 360.dp, "$control: $bounds")
        end = bounds.right
    }
    val layouts = mutableListOf<TextLayoutResult>()
    onNodeWithTag("singbox_title", useUnmergedTree = true)
        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    val title = layouts.single()
    assertTrue(
        title.getLineStart(0) == 0 && title.getLineEnd(0, visibleEnd = true) == title.layoutInput.text.length,
    )
    assertTrue(!title.isLineEllipsized(0))
    assertTrue(
        (0 until title.layoutInput.text.length).all { offset ->
            val bounds = title.getBoundingBox(offset)
            val horizontal = bounds.left >= 0f && bounds.right <= title.size.width
            val vertical = bounds.top >= 0f && bounds.bottom <= title.size.height
            horizontal && vertical
        },
    )
    assertTrue(
        title.lineCount == 1 && !title.hasVisualOverflow,
        "title: lines=${title.lineCount}, size=${title.size}, " +
            "paragraph=${title.multiParagraph.width}x${title.multiParagraph.height}, " +
            "constraints=${title.layoutInput.constraints}, " +
            "overflowWidth=${title.didOverflowWidth}, overflowHeight=${title.didOverflowHeight}",
    )
    onNodeWithTag("singbox_bye_dpi_chain").assertIsEnabled().assertIsOff()
    onNodeWithTag("singbox_chain_add").assertIsNotEnabled()
    onNodeWithText("Primary").assertIsSelected().assertIsEnabled()
}

internal fun SemanticsNodeInteractionsProvider.selectAutomaticGroup(group: String, profile: String) {
    onNodeWithTag("singbox_bye_dpi_chain").assertIsOn()
    onNodeWithTag("singbox-profile-menu-$profile").performClick()
    onNodeWithText("Pin").assertIsEnabled().performClick()
    onNodeWithTag("singbox_more_button").assertDoesNotExist()
    onNodeWithTag("singbox-group-auto-$group").assertIsDisplayed().assertIsNotSelected().performClick()
}

internal fun SemanticsNodeInteractionsProvider.checkAutomaticGroup(group: String) {
    onNodeWithTag("singbox-group-auto-$group").assertIsSelected()
    onNodeWithTag("singbox_auto_mode_item").assertIsNotSelected()
    onNodeWithText("Primary").assertIsNotSelected().assertIsEnabled()
    onNodeWithTag("singbox_chain_add").assertIsEnabled()
    onNodeWithTag("singbox_bye_dpi_chain").assertIsOn()
}
