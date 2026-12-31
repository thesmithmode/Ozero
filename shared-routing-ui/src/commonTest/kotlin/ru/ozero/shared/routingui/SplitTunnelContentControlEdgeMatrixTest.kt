package ru.ozero.shared.routingui

import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class SplitTunnelContentControlEdgeMatrixTest {
    @Test
    fun segmentedControlsExposeSelectedDisabledAndChangeCallbacks() = runComposeUiTest {
        var selectedMode by mutableStateOf("allowlist")
        val changes = mutableListOf<String>()
        setContent {
            MaterialTheme {
                content(
                    selectedModeId = selectedMode,
                    editable = true,
                    options = listOf(
                        RoutingModeOption("allowlist", "Allowlist", "Only selected apps"),
                        RoutingModeOption("blocklist", "Blocklist", "All except selected apps"),
                        RoutingModeOption("disabled", "Disabled", "Not supported", enabled = false),
                    ),
                    onModeChange = {
                        selectedMode = it
                        changes += it
                    },
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "allowlist").assertIsSelected()
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "blocklist").assertIsNotSelected()
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "disabled").assertIsNotEnabled()
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "blocklist").performClick()

        assertEquals(listOf("blocklist"), changes)
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "blocklist").assertIsSelected()
    }

    @Test
    fun platformFieldsAllowInputOnlyWhenBothGatesAreOpen() = runComposeUiTest {
        val changedValues = mutableListOf<String>()
        var fieldValue by mutableStateOf("browser.exe")
        setContent {
            MaterialTheme {
                content(
                    selectedModeId = "unknown",
                    editable = true,
                    options = emptyList(),
                    platformFields = listOf(
                        RoutingPlatformField(
                            id = "process-path",
                            label = "Process path",
                            value = fieldValue,
                            description = "Executable path",
                            enabled = true,
                            onValueChange = {
                                fieldValue = it
                                changedValues += it
                            },
                        ),
                    ),
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertExists()
        onNodeWithText("Executable path").assertExists()
        onAllNodesWithText("Process path")[1].performTextClearance()
        onAllNodesWithText("Process path")[1].performTextInput("browser.exe --private")

        assertEquals("browser.exe --private", changedValues.last())
    }

    @Test
    fun appIconLoaderCanPopulateAVisibleNonSystemRow() = runComposeUiTest {
        val loadedIds = mutableListOf<String>()
        val icon = ImageBitmap(width = 1, height = 1)
        setContent {
            MaterialTheme {
                content(
                    selectedModeId = "blocklist",
                    editable = true,
                    options = listOf(RoutingModeOption("blocklist", "Blocklist", "All except selected apps")),
                    apps = listOf(
                        RoutingAppRow(
                            id = "browser",
                            label = "Browser",
                            detail = "browser.exe",
                            isSystem = false,
                            selected = false,
                        ),
                    ),
                    iconLoader = { id ->
                        loadedIds += id
                        icon
                    },
                )
            }
        }

        waitForIdle()
        onNodeWithTag(SplitTunnelContentTags.APP_ROW_PREFIX + "browser").assertExists()
        onNodeWithText("System app").assertDoesNotExist()
        assertEquals(listOf("browser"), loadedIds)
    }

    @Test
    fun visibleAppIconRefreshesWithoutResettingSelectionOrScroll() = runComposeUiTest {
        val target = "app-10"
        val neighbour = "app-11"
        var rows by mutableStateOf(
            (0..19).map { i ->
                RoutingAppRow("app-$i", "App $i", "package.$i", false, i == 10)
            },
        )
        val otherIcon = ImageBitmap(width = 1, height = 1)
        var targetIcon: ImageBitmap? = null
        val calls = mutableMapOf<String, Int>()
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = listOf(RoutingModeOption("allowlist", "Allowlist", "Selected apps only")),
                    selectedModeId = "allowlist",
                    query = "",
                    apps = rows,
                    selectedCount = 1,
                    editable = true,
                    labels = SplitTunnelContentLabels("Search", "No apps", "System", "Disabled", "", "", "", ""),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> error("Refreshing an icon must not change app selection") },
                    iconLoader = { id ->
                        calls[id] = (calls[id] ?: 0) + 1
                        if (id == target) targetIcon else otherIcon
                    },
                    modifier = Modifier.height(420.dp),
                )
            }
        }
        onNodeWithTag(SplitTunnelContentTags.APPS_LIST).performScrollToIndex(10)
        val targetTag = SplitTunnelContentTags.APP_ROW_PREFIX + target
        val row = onNodeWithTag(targetTag)
        row.assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.APP_ROW_PREFIX + neighbour).assertIsDisplayed()
        onNodeWithText("?").assertIsDisplayed()
        val originalBounds = row.fetchSemanticsNode().boundsInRoot
        val initialCalls = runOnIdle { calls.toMap() }
        runOnIdle {
            targetIcon = ImageBitmap(width = 2, height = 2)
            rows = rows.map { if (it.id == target) it.copy(iconRevision = 1) else it }
        }
        onNodeWithText("?").assertDoesNotExist()
        runOnIdle {
            assertEquals(initialCalls.getValue(target) + 1, calls[target])
            assertEquals(initialCalls.getValue(neighbour), calls[neighbour])
        }
        assertEquals(originalBounds, row.fetchSemanticsNode().boundsInRoot)
        onNode(isToggleable() and hasAnyAncestor(hasTestTag(targetTag)), useUnmergedTree = true).assertIsOn()
        runOnIdle {
            targetIcon = null
            rows = rows.map { if (it.id == target) it.copy(iconRevision = 2) else it }
        }
        onNodeWithText("?").assertIsDisplayed()
        runOnIdle {
            assertEquals(initialCalls.getValue(target) + 2, calls[target])
            assertEquals(initialCalls.getValue(neighbour), calls[neighbour])
        }
        assertEquals(originalBounds, row.fetchSemanticsNode().boundsInRoot)
        onNode(isToggleable() and hasAnyAncestor(hasTestTag(targetTag)), useUnmergedTree = true).assertIsOn()
    }

    @Composable
    private fun content(
        selectedModeId: String,
        editable: Boolean,
        options: List<RoutingModeOption>,
        apps: List<RoutingAppRow> = emptyList(),
        platformFields: List<RoutingPlatformField> = emptyList(),
        iconLoader: suspend (String) -> ImageBitmap? = { null },
        onModeChange: (String) -> Unit = {},
    ) {
        SplitTunnelContent(
            options = options,
            selectedModeId = selectedModeId,
            query = "",
            apps = apps,
            selectedCount = 0,
            editable = editable,
            labels = SplitTunnelContentLabels(
                search = "Search apps",
                noApps = "No apps found",
                systemApp = "System app",
                disabled = "Editing disabled",
                unavailable = "Unavailable",
                selected = "Selected",
                available = "Available",
                unavailableMode = "Unavailable mode",
            ),
            onModeChange = onModeChange,
            onQueryChange = {},
            onToggleApp = { _, _ -> },
            iconLoader = iconLoader,
            presentation = SplitTunnelPresentation(
                platformFields = platformFields,
            ),
        )
    }
}
