package ru.ozero.app.ui.settings.engines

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
import androidx.compose.ui.unit.dp
import kotlin.test.assertTrue

internal fun SemanticsNodeInteractionsProvider.checkSingboxToolbar() {
    val controls = listOf("back", "add", "ping_all", "refresh_all", "more", "advanced_settings")
    var end = 0.dp
    for (control in controls) {
        val button = onNodeWithTag("singbox_${control}_button").assertIsDisplayed().assertIsEnabled()
        val bounds = button.getUnclippedBoundsInRoot()
        assertTrue(bounds.left >= end && bounds.right <= 360.dp, "$control: $bounds")
        end = bounds.right
    }
    onNodeWithTag("singbox_bye_dpi_chain").assertIsEnabled().assertIsOff()
    onNodeWithTag("singbox_chain_add").assertIsNotEnabled()
    onNodeWithText("Primary").assertIsSelected().assertIsEnabled()
}

internal fun SemanticsNodeInteractionsProvider.selectAutomaticGroup(group: String) {
    onNodeWithTag("singbox_bye_dpi_chain").assertIsOn()
    onNodeWithTag("singbox_more_button").performClick()
    onNodeWithTag("singbox-menu-auto").assertIsEnabled()
    onNodeWithText("Pin").assertIsEnabled().performClick()
    onNodeWithTag("singbox-group-auto-$group").assertIsDisplayed().assertIsNotSelected().performClick()
}

internal fun SemanticsNodeInteractionsProvider.checkAutomaticGroup(group: String) {
    onNodeWithTag("singbox-group-auto-$group").assertIsSelected()
    onNodeWithTag("singbox_auto_mode_item").assertIsNotSelected()
    onNodeWithText("Primary").assertIsNotSelected().assertIsEnabled()
    onNodeWithTag("singbox_chain_add").assertIsEnabled()
    onNodeWithTag("singbox_bye_dpi_chain").assertIsOn()
}
