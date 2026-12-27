package ru.ozero.shared.routingui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
abstract class SplitTunnelContentBranchMatrixTest {
    @Test
    fun applicationModeShowsEmptyStateOrRowsAndNormalizesModeMatching() = runComposeUiTest {
        setContent {
            MaterialTheme {
                content(
                    selectedModeId = "ALLOWLIST",
                    apps = emptyList(),
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.SEARCH).assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.EMPTY).assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.APPS_LIST).assertDoesNotExist()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertDoesNotExist()
    }

    @Test
    fun selectedApplicationModeRendersRowsAndCustomSearchCallback() = runComposeUiTest {
        var changedQuery: String? = null
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options(),
                    selectedModeId = "blocklist",
                    query = "",
                    apps = listOf(app("browser", selected = true), app("terminal", system = true)),
                    selectedCount = 1,
                    editable = true,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = { changedQuery = it },
                    onToggleApp = { _, _ -> },
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.APPS_LIST).assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.APP_ROW_PREFIX + "browser").assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.APP_ROW_PREFIX + "terminal").assertIsDisplayed()
        onNodeWithText("System app").assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.SEARCH).performTextInput("term")
        assertEquals("term", changedQuery)
    }

    @Test
    fun unknownModeShowsOptionalDescriptionAndPlatformFieldGating() = runComposeUiTest {
        var changed = false
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options(),
                    selectedModeId = "unknown",
                    query = "ignored",
                    apps = listOf(app("browser")),
                    selectedCount = 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                    presentation = SplitTunnelPresentation(
                        selectedModeDescription = "Explicit fallback",
                        platformFields = listOf(
                            RoutingPlatformField("path", "Path", "", "Path selector", enabled = false) {
                                changed = true
                            },
                        ),
                    ),
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertIsDisplayed()
        onNodeWithText("Explicit fallback").assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.SEARCH).assertDoesNotExist()
        onNodeWithText("Path selector").assertIsDisplayed()
        onNodeWithText("Unavailable").assertIsDisplayed()
        onNode(hasSetTextAction()).assertDoesNotExist()
        assertEquals(false, changed)
    }

    @Test
    fun modeCardsExposeAvailabilityAndOnlyEnabledEditableOptionsRespond() = runComposeUiTest {
        var changedMode: String? = null
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options().filterNot { it.id == "blocklist" },
                    selectedModeId = "custom",
                    query = "",
                    apps = emptyList(),
                    selectedCount = 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = { changedMode = it },
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                    presentation = SplitTunnelPresentation(
                        modePresentation = RoutingModePresentation.Cards,
                    ),
                )
            }
        }

        onNodeWithText("Selected").assertExists()
        onNodeWithText("Available").assertExists()
        onNodeWithText("Unavailable mode").assertExists()
        onNodeWithText("Allowlist").performClick()
        assertEquals("allowlist", changedMode)
    }

    @Test
    fun readOnlyApplicationModeAndClearAllRespectSelectionCount() = runComposeUiTest {
        var cleared = false
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options(),
                    selectedModeId = "allowlist",
                    query = "already set",
                    apps = listOf(app("browser", selected = true)),
                    selectedCount = 1,
                    editable = false,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> error("read-only rows cannot toggle") },
                    onClearAll = { cleared = true },
                    presentation = SplitTunnelPresentation(
                        showClearAll = true,
                    ),
                )
            }
        }

        onNodeWithTag(SplitTunnelContentTags.DISABLED_BANNER).assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.SEARCH).assertIsNotEnabled()
        onNodeWithText("Clear all").assertIsNotEnabled()
        assertEquals(false, cleared)
    }

    @Test
    fun clearAllIsHiddenWhenSelectionIsEmptyAndDescriptionCanBeSuppressed() = runComposeUiTest {
        setContent {
            MaterialTheme {
                SplitTunnelContent(
                    options = options(),
                    selectedModeId = "direct",
                    query = "",
                    apps = emptyList(),
                    selectedCount = 0,
                    editable = true,
                    labels = labels(),
                    onModeChange = {},
                    onQueryChange = {},
                    onToggleApp = { _, _ -> },
                    presentation = SplitTunnelPresentation(
                        showClearAll = true,
                        showSelectedModeDescription = false,
                    ),
                )
            }
        }

        onNodeWithText("Clear all").assertDoesNotExist()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertDoesNotExist()
        onNodeWithTag(SplitTunnelContentTags.SEARCH).assertDoesNotExist()
    }

    private fun options() = listOf(
        RoutingModeOption("allowlist", "Allowlist", "Only selected apps"),
        RoutingModeOption("blocklist", "Blocklist", "All except selected apps"),
        RoutingModeOption("custom", "Custom", "Custom selection"),
        RoutingModeOption("disabled", "Disabled", "Split tunnel unavailable", enabled = false),
    )

    private fun app(id: String, selected: Boolean = false, system: Boolean = false) = RoutingAppRow(
        id = id,
        label = id.replaceFirstChar(Char::uppercase),
        detail = "$id.exe",
        isSystem = system,
        selected = selected,
    )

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

    @Composable
    private fun content(selectedModeId: String, apps: List<RoutingAppRow>) {
        SplitTunnelContent(
            options = options(),
            selectedModeId = selectedModeId,
            query = "",
            apps = apps,
            selectedCount = 0,
            editable = true,
            labels = labels(),
            onModeChange = {},
            onQueryChange = {},
            onToggleApp = { _, _ -> },
        )
    }
}
