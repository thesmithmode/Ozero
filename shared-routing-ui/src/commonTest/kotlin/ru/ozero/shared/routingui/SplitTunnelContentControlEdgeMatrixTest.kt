package ru.ozero.shared.routingui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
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
