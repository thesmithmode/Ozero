package ru.ozero.shared.routingui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class SplitTunnelContentSelectionMatrixTest {
    @Test
    fun clearAllTruthTableCombinesVisibilitySelectionAndEditability() = runComposeUiTest {
        val cases = listOf(
            ClearAllCase(show = false, selectedCount = 0, editable = false),
            ClearAllCase(show = false, selectedCount = 4, editable = true),
            ClearAllCase(show = true, selectedCount = 0, editable = true),
            ClearAllCase(show = true, selectedCount = 4, editable = false),
            ClearAllCase(show = true, selectedCount = 4, editable = true),
        )
        var current by mutableStateOf(cases.first())
        var clearCalls = 0

        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = listOf(RoutingModeOption("custom", "Custom", "Custom policy")),
                    selectedModeId = "custom",
                    query = "",
                    apps = emptyList(),
                    selectedCount = current.selectedCount,
                    editable = current.editable,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                    onClearAll = { clearCalls++ },
                    presentation = SplitTunnelPresentation(
                        showClearAll = current.show,
                        clearAllLabel = "Remove all selections",
                        showSelectedModeDescription = false,
                    ),
                    modifier = Modifier.testTag("external-${current.show}-${current.selectedCount}"),
                )
            }
        }

        cases.forEach { case ->
            current = case
            waitForIdle()

            onNodeWithTag("external-${case.show}-${case.selectedCount}").assertExists()
            val visible = case.show && case.selectedCount > 0
            if (!visible) {
                onNodeWithText("Remove all selections").assertDoesNotExist()
            } else if (case.editable) {
                onNodeWithText("Remove all selections").assertIsDisplayed().assertIsEnabled().performClick()
            } else {
                onNodeWithText("Remove all selections").assertIsDisplayed().assertIsNotEnabled()
            }
        }

        assertEquals(1, clearCalls)
    }

    @Test
    fun applicationSelectionCallbackReportsBothDirectionsAcrossIconSources() = runComposeUiTest {
        val icon = ImageBitmap(width = 1, height = 1)
        val changes = mutableListOf<Pair<String, Boolean>>()
        var selected by mutableStateOf(false)
        var usePreloadedIcon by mutableStateOf(false)

        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = listOf(RoutingModeOption("allowlist", "Allowlist", "Selected apps only")),
                    selectedModeId = "ALLOWLIST",
                    query = "",
                    apps = listOf(
                        RoutingAppRow(
                            id = "browser",
                            label = "Browser",
                            detail = "browser.exe",
                            isSystem = false,
                            selected = selected,
                            icon = if (usePreloadedIcon) icon else null,
                        ),
                    ),
                    selectedCount = if (selected) 1 else 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { id, checked ->
                        changes += id to checked
                        selected = checked
                    },
                    iconLoader = if (usePreloadedIcon) {
                        { error("A supplied row icon must bypass the asynchronous loader") }
                    } else {
                        { null }
                    },
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.APP_ROW_PREFIX + "browser").assertIsDisplayed()
        usePreloadedIcon = true
        waitForIdle()
        onNodeWithTag(SplitTunnelContentTags.APP_ROW_PREFIX + "browser").assertIsDisplayed()
        onAllNodes(isToggleable())[0].performClick()
        onAllNodes(isToggleable())[0].performClick()

        assertEquals(listOf("browser" to true, "browser" to false), changes)
    }

    @Test
    fun selectionSurvivesFilteringAndReadOnlyReloadAcrossModePresentations() = runComposeUiTest {
        var mode by mutableStateOf("all")
        var query by mutableStateOf("")
        var editable by mutableStateOf(true)
        var loading by mutableStateOf(false)
        var presentation by mutableStateOf(RoutingModePresentation.Segmented)
        var selected by mutableStateOf(setOf<String>())
        val entries = listOf(
            RoutingAppRow("one", "Browser", "Browser A", false, false),
            RoutingAppRow("two", "Browser", "Browser B", true, false),
        )
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = listOf(
                        RoutingModeOption("all", "All", "All traffic"),
                        RoutingModeOption("allowlist", "Allow", "Selected only"),
                        RoutingModeOption("blocklist", "Bypass", "Others only"),
                    ),
                    selectedModeId = mode,
                    query = query,
                    apps = entries.filter { it.detail.contains(query) }.map { it.copy(selected = it.id in selected) },
                    selectedCount = selected.size,
                    editable = editable,
                    labels = labels(),
                    onModeChange = { mode = it },
                    onQueryChange = { query = it },
                    onToggleApp = { id, checked -> selected = if (checked) selected + id else selected - id },
                    onClearAll = { selected = emptySet() },
                    presentation = SplitTunnelPresentation(
                        showClearAll = true,
                        modePresentation = presentation,
                        loading = loading,
                    ),
                )
            }
        }

        onNodeWithText("All traffic").assertExists()
        onNodeWithText("Allow").performClick()
        val search = onNodeWithTag(SplitTunnelContentTags.SEARCH)
        search.performTextReplacement("Browser B")
        onNodeWithText("System app").assertExists()
        onNodeWithText("Browser A").assertDoesNotExist()
        onNode(isToggleable()).performClick()
        assertEquals(setOf("two"), selected)
        search.performTextReplacement("missing")
        onNodeWithTag(SplitTunnelContentTags.EMPTY).assertExists()
        runOnIdle { loading = true }
        onNodeWithTag(SplitTunnelContentTags.LOADING).assertExists()
        search.assertDoesNotExist()
        runOnIdle {
            loading = false
            editable = false
            presentation = RoutingModePresentation.Cards
            query = "Browser B"
        }
        search.assertIsNotEnabled()
        onNode(isToggleable()).assertIsOn().assertIsNotEnabled()
        onNodeWithText("Editing disabled").assertExists()
        runOnIdle { editable = true }
        onNodeWithText("Bypass").performClick()
        onNode(isToggleable()).assertIsOn().assertIsEnabled()
        assertEquals("blocklist", mode)
        onNodeWithText("All").performClick()
        search.assertDoesNotExist()
        onNodeWithText("Clear all").performClick()
        onNodeWithText("Clear all").assertDoesNotExist()
        onNodeWithText("Allow").performClick()
        onNode(isToggleable()).assertIsOff()
        assertEquals(emptySet(), selected)
    }

    private fun labels() = SplitTunnelContentLabels(
        search = "Search apps",
        noApps = "No apps found",
        systemApp = "System app",
        disabled = "Editing disabled",
        unavailable = "Unavailable",
        selected = "Selected",
        available = "Available",
        unavailableMode = "Unavailable mode",
    )

    private data class ClearAllCase(val show: Boolean, val selectedCount: Int, val editable: Boolean)
}
