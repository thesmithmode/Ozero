package ru.ozero.shared.routingui

import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class SplitTunnelContentTest {
    @Test
    fun narrowSegmentsKeepMatchingBoundsWhenOnlyOneLabelWraps() = runComposeUiTest {
        var clicked = ""
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = listOf(
                        RoutingModeOption("all", "Все", ""),
                        RoutingModeOption("lan", "Обход локальной сети", ""),
                    ),
                    selectedModeId = "all",
                    query = "",
                    apps = emptyList(),
                    selectedCount = 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = { clicked = it },
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                    modifier = Modifier.width(240.dp),
                )
            }
        }
        val compact = onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "all")
        val wrapped = onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "lan")
        val shortBounds = compact.fetchSemanticsNode().boundsInRoot
        val tallBounds = wrapped.fetchSemanticsNode().boundsInRoot
        assertEquals(tallBounds.top, shortBounds.top)
        assertEquals(tallBounds.bottom, shortBounds.bottom)
        wrapped.assertIsDisplayed().performClick()
        runOnIdle { assertEquals("lan", clicked) }
    }

    @Test
    fun loadingStateShowsOnlyTheProgressIndicator() = runComposeUiTest {
        setContent {
            MaterialTheme {
                content(loading = true)
            }
        }

        onNodeWithTag(SplitTunnelContentTags.LOADING).assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.SEARCH).assertDoesNotExist()
        onNodeWithTag(SplitTunnelContentTags.APPS_LIST).assertDoesNotExist()
    }

    @Test
    fun editableSegmentedModeFiltersAndSelectsApplications() = runComposeUiTest {
        var selectedMode = "allowlist"
        var toggled: Pair<String, Boolean>? = null
        var cleared = false
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options(),
                    selectedModeId = selectedMode,
                    query = "",
                    apps = listOf(appRow()),
                    selectedCount = 1,
                    editable = true,
                    labels = labels(),
                    onModeChange = { selectedMode = it },
                    onQueryChange = {},
                    onToggleApp = { id, selected -> toggled = id to selected },
                    onClearAll = { cleared = true },
                    presentation = SplitTunnelPresentation(
                        showClearAll = true,
                    ),
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.SEARCH).assertExists()
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "blocklist").performClick()
        onAllNodes(isToggleable()).onFirst().performClick()
        onNodeWithText("Clear all").performClick()

        assertEquals("blocklist", selectedMode)
        assertEquals("browser", toggled?.first)
        assertEquals(true, toggled?.second)
        assertEquals(true, cleared)
    }

    @Test
    fun readOnlyCardModeDisablesEditingAndShowsUnavailableFields() = runComposeUiTest {
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options(),
                    selectedModeId = "disabled",
                    query = "",
                    apps = emptyList(),
                    selectedCount = 0,
                    editable = false,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> error("Read-only applications cannot be changed") },
                    presentation = SplitTunnelPresentation(
                        modePresentation = RoutingModePresentation.Cards,
                        platformFields = listOf(
                            RoutingPlatformField(
                                id = "process-path",
                                label = "Process path",
                                value = "browser.exe",
                                description = "Unavailable on this platform",
                                enabled = true,
                            ),
                        ),
                    ),
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.DISABLED_BANNER).assertExists()
        onNodeWithText("Unavailable").assertExists()
        onNodeWithText("Process path").assertExists()
        onNodeWithText("Disabled").assertExists()
        onNodeWithText("Unavailable mode").assertExists()
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "allowlist").assertDoesNotExist()
    }

    @Test
    fun missingModeUsesEmptyDescriptionAndDoesNotShowApplicationControls() = runComposeUiTest {
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = listOf(RoutingModeOption("custom", "Custom", "Mode description")),
                    selectedModeId = "missing",
                    query = "ignored",
                    apps = emptyList(),
                    selectedCount = 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                    presentation = SplitTunnelPresentation(
                        selectedModeDescription = null,
                    ),
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.SEARCH).assertDoesNotExist()
        onNodeWithTag(SplitTunnelContentTags.APPS_LIST).assertDoesNotExist()
    }

    @Test
    fun preloadedAppIconIsReusedWithoutCallingIconLoader() = runComposeUiTest {
        val icon = ImageBitmap(width = 1, height = 1)
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options(),
                    selectedModeId = "blocklist",
                    query = "",
                    apps = listOf(appRow().copy(isSystem = false, icon = icon)),
                    selectedCount = 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                    iconLoader = { error("A provided icon should be reused") },
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.APP_ROW_PREFIX + "browser").assertIsDisplayed()
        onNodeWithText("?").assertDoesNotExist()
    }

    @Test
    fun selectedModeDescriptionUsesModeDefaultWhenNoOverrideIsProvided() = runComposeUiTest {
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = listOf(RoutingModeOption("custom", "Custom", "Mode description")),
                    selectedModeId = "CUSTOM",
                    query = "",
                    apps = emptyList(),
                    selectedCount = 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertIsDisplayed()
        onNodeWithText("Mode description").assertIsDisplayed()
    }

    private fun options() = listOf(
        RoutingModeOption("allowlist", "Allowlist", "Only selected apps"),
        RoutingModeOption("blocklist", "Blocklist", "All except selected apps"),
        RoutingModeOption("disabled", "Disabled", "Split tunnel is unavailable", enabled = false),
    )

    private fun appRow() = RoutingAppRow(
        id = "browser",
        label = "Browser",
        detail = "browser.exe",
        isSystem = true,
        selected = false,
    )

    private fun labels() = SplitTunnelContentLabels(
        search = "Search",
        noApps = "No apps",
        systemApp = "System app",
        disabled = "Editing is disabled",
        unavailable = "Unavailable",
        selected = "Selected",
        available = "Available",
        unavailableMode = "Unavailable mode",
    )

    @Composable
    private fun content(loading: Boolean = false) {
        SplitTunnelContent(
            options = options(),
            selectedModeId = "disabled",
            query = "",
            apps = emptyList(),
            selectedCount = 0,
            editable = true,
            labels = labels(),
            onModeChange = {},
            onQueryChange = {},
            onToggleApp = { _, _ -> },
            presentation = SplitTunnelPresentation(loading = loading),
        )
    }
}
