package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp

internal class FptnScreenLifecycleFixture {
    var hasToken by mutableStateOf(true)
    var enabled by mutableStateOf(true)
    var picked by mutableStateOf("Automatic")

    @Composable
    fun Content() {
        MaterialTheme {
            Box(Modifier.size(400.dp, 760.dp)) {
                FptnSharedScreen(
                    state = screenState(),
                    actions = FptnScreenActions({}, {}, {}, { picked = "Automatic" }),
                    scrollState = rememberScrollState(),
                    title = "FPTN",
                    onBack = {},
                    snackbar = remember { SnackbarHostState() },
                    categories = FptnCategories(emptyList(), null, emptyList(), null),
                    sni = null,
                    closeLabel = "Close",
                    experimental = experimentalSettings(),
                    serverPickerKey = hasToken,
                )
            }
        }
    }

    private fun screenState(): FptnScreenState = FptnScreenState(
        token = if (hasToken) "fixture-token" else "",
        tokenError = null,
        tokenLabels = FptnTokenLabels("Token", "Access", "Token", "Save", "Edit", "Get token"),
        tokenEditing = !hasToken,
        tokenSaving = false,
        bypassTitle = "Mode",
        bypassSummary = "Current mode",
        serverTitle = "Servers",
        serverSummary = if (hasToken) picked else "Token required",
        hasToken = hasToken,
        serverEnabled = enabled,
        autoLabel = "Automatic",
        autoSelected = picked == "Automatic",
        servers = if (hasToken) {
            listOf(
                FptnServerChoice("north", "North", "", picked == "North", "fptn_server_North", { picked = "North" }),
                FptnServerChoice("south", "South", "", picked == "South", "fptn_server_South", { picked = "South" }),
            )
        } else {
            emptyList()
        },
    )

    private fun experimentalSettings() = FptnExperimental(
        "Experimental", "Experimental", "Reconnect", "Network", "IP", "Attempts",
        { it.toString() }, { it.toString() }, "Other", "Reset", "Save", "Cancel",
        true, false, 5, 2, true, { _, _, _, _, _ -> },
    )
}

/** The same externally cleared and restored token must never revive an old picker. */
internal fun SemanticsNodeInteractionsProvider.checkFptnTokenRemoval(
    requiredSummary: String,
    changeToken: (Boolean) -> Unit,
) {
    onNodeWithTag("fptn_server_list").performScrollTo().performClick()
    onNodeWithTag("fptn_server_North").assertIsDisplayed()
    changeToken(false)

    onNodeWithTag("fptn_server_North").assertDoesNotExist()
    onNodeWithTag("fptn_server_auto").assertDoesNotExist()
    onNodeWithTag("fptn_no_token", useUnmergedTree = true).performScrollTo().assertTextContains(requiredSummary)
    onNodeWithTag("fptn_server_list").assert(!hasClickAction())

    changeToken(true)
    onNodeWithTag("fptn_server_North").assertDoesNotExist()
}

internal fun SemanticsNodeInteractionsProvider.selectFptnSouth() {
    onNodeWithTag("fptn_server_list").performScrollTo().performClick()
    onNodeWithTag("fptn_server_South").performClick()
    onNodeWithTag("fptn_server_North").assertDoesNotExist()
}
