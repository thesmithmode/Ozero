package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.dismissStrategySettingsSheet(settle: () -> Unit = { waitForIdle() }) {
    val sheet = hasTestTag("strategy_settings_sheet")
    val dismiss = SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)
    onNode(sheet).assertIsDisplayed()
    settle()
    onNode(dismiss and (sheet or hasAnyAncestor(sheet)))
        .assertIsDisplayed()
        .performSemanticsAction(SemanticsActions.Dismiss)
    waitForIdle()
    settle()
    onNodeWithTag("strategy_settings_sheet").assertDoesNotExist()
}
