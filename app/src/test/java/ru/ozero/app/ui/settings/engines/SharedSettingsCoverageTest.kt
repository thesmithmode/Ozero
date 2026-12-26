package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedSettingsCoverageTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun subscriptionFieldsRespectOptionalLabelsErrorsTagsAndEditability() {
        val mode = mutableIntStateOf(0)
        val name = mutableStateOf("")
        val url = mutableStateOf("")
        rule.setContent {
            OzeroTheme {
                if (mode.intValue == 0) {
                    SingboxSubscriptionFields(
                        name.value, url.value, SingboxSubscriptionFieldLabels("Name", "URL"),
                        { name.value = it }, { url.value = it },
                    )
                } else {
                    SingboxSubscriptionFields(
                        name = name.value,
                        url = url.value,
                        labels = SingboxSubscriptionFieldLabels("Name", "URL", "Optional name"),
                        onNameChange = { name.value = it },
                        onUrlChange = { url.value = it },
                        nameEnabled = mode.intValue != 1,
                        urlEnabled = mode.intValue != 1,
                        urlError = "Invalid URL",
                        nameTag = "subscription-name",
                        urlTag = "subscription-url",
                    )
                }
            }
        }
        rule.onNodeWithText("Name").assertIsEnabled()
        rule.onNodeWithText("Invalid URL").assertDoesNotExist()
        rule.runOnIdle { mode.intValue = 1 }
        rule.onNodeWithTag("subscription-name").assertIsNotEnabled()
        rule.onNodeWithTag("subscription-url").assertIsNotEnabled()
        rule.onNodeWithText("Invalid URL").assertIsDisplayed()
        rule.runOnIdle { mode.intValue = 2 }
        rule.onNodeWithTag("subscription-name").performClick()
        rule.onNodeWithText("Optional name").assertExists()
        rule.onNodeWithTag("subscription-name").performTextInput("Office")
        rule.onNodeWithTag("subscription-url").performTextInput("https://example.org/sub")
        assertEquals("Office", name.value)
        assertEquals("https://example.org/sub", url.value)
    }

    @Test
    fun urLocationAndTrafficExposeOnlyAvailableActions() {
        var trafficClicks = 0
        var locationClicks = 0
        val query = mutableStateOf("")
        rule.setContent {
            OzeroTheme {
                Column {
                    UrnetworkLocationSearch(
                        query.value, "Search locations", { query.value = it }, Modifier.testTag("location-search"),
                    )
                    UrnetworkSharedTrafficRow("Read only", value = { Text("0 MB") })
                    UrnetworkSharedTrafficRow("Traffic", value = { Text("3 MB") }, onClick = { trafficClicks++ })
                    UrnetworkLocationListItem("Default", "", 0, false, onClick = { locationClicks++ })
                    UrnetworkLocationListItem(
                        "Unstable private", "🇩🇪", 4, true, onClick = { locationClicks++ },
                        enabled = false, isStable = false, isStrongPrivacy = true,
                    )
                }
            }
        }
        rule.onNodeWithTag("location-search").performTextInput("Berlin")
        assertEquals("Berlin", query.value)
        rule.onNodeWithText("Traffic").performClick()
        rule.onNodeWithText("Default").performClick()
        rule.onNodeWithText("Unstable private").assertIsNotEnabled().assertIsSelected()
        rule.onNodeWithText("☁️").assertExists()
        rule.onNodeWithText("🕶️").assertExists()
        rule.onNodeWithText("4").assertExists()
        assertEquals(1, trafficClicks)
        assertEquals(1, locationClicks)
    }

    @Test
    fun singboxConfirmationSeparatesDisabledAndEnabledActions() {
        val enabled = mutableStateOf(false)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                SingboxConfirmDialog(
                    title = "Remove source?",
                    message = "Saved profiles will be removed.",
                    confirmLabel = "Remove",
                    cancelLabel = "Cancel",
                    onConfirm = { events += "remove" },
                    onDismiss = { events += "cancel" },
                    confirmEnabled = enabled.value,
                    modifier = Modifier.testTag("confirm-surface"),
                )
            }
        }
        rule.onNodeWithTag("confirm-surface").assertExists()
        rule.onNodeWithText("Remove").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { enabled.value = true }
        rule.onNodeWithText("Remove").assertIsEnabled().performClick()
        assertEquals(listOf("cancel", "remove"), events)
    }

    @Test
    fun transportSelectorHandlesSelectionAndOptionalApply() {
        val selected = mutableStateOf(WarpMasqueChoice.WARP)
        val showApply = mutableStateOf(false)
        var applies = 0
        rule.setContent {
            OzeroTheme {
                WarpMasqueTransportSelector(
                    selected = selected.value,
                    warpLabel = "WARP",
                    masqueLabel = "MASQUE",
                    applyLabel = "Apply",
                    applyVisible = showApply.value,
                    applyEnabled = selected.value == WarpMasqueChoice.MASQUE,
                    onSelect = { selected.value = it },
                    onApply = { applies++ },
                )
            }
        }
        rule.onNodeWithTag("warp_transport_apply").assertDoesNotExist()
        rule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        rule.runOnIdle { showApply.value = true }
        rule.onNodeWithTag("warp_transport_apply").assertIsEnabled().performClick()
        rule.onNodeWithTag("warp_transport_awg").performClick().assertIsSelected()
        rule.onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
        assertEquals(1, applies)
    }

    @Test
    fun urModeControlsPreserveWindowAndInvertedDirectChoice() {
        val selected = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(true)
        val labels = UrnetworkModeLabels(
            "Mode", listOf("auto" to "Auto", "quality" to "Quality"), "Select mode", "Fixed IP", "Privacy",
        )
        rule.setContent {
            OzeroTheme {
                UrnetworkModeSection(
                    selected.value, fixed.value, direct.value, labels,
                    onSelect = { selected.value = it },
                    onToggleFixedIp = { fixed.value = it },
                    onToggleAllowDirect = { direct.value = it },
                    enabled = true,
                    modeTestTagPrefix = "ur-mode-",
                    switchTagsOnControl = true,
                )
            }
        }
        rule.onNodeWithTag("ur-mode-quality").performClick().assertIsSelected()
        rule.onNodeWithTag("urnetwork_toggle_fixed_ip").performClick()
        rule.onNodeWithTag("urnetwork_toggle_enhanced_anonymization").performClick()
        assertEquals("quality", selected.value)
        assertEquals(true, fixed.value)
        assertEquals(false, direct.value)
    }

    @Test
    fun urSettingsCardKeepsOptionalProvideAndCheckIpActionsDistinct() {
        var checks = 0
        rule.setContent {
            OzeroTheme {
                Column {
                    UrnetworkSettingsCard(
                        traffic = { Text("Traffic default") },
                        mode = { Text("Mode default") },
                        checkIp = { UrnetworkCheckIpRow("Check default", onClick = { checks++ }) },
                    )
                    UrnetworkSettingsCard(
                        provide = { Text("Provide") },
                        traffic = { Text("Traffic explicit") },
                        mode = { Text("Mode explicit") },
                        checkIp = { Text("IP unavailable") },
                    )
                }
            }
        }
        rule.onNodeWithText("Provide").assertExists()
        rule.onNodeWithText("Traffic default").assertExists()
        rule.onNodeWithText("Traffic explicit").assertExists()
        rule.onNodeWithText("Check default").performClick()
        assertEquals(1, checks)
    }

    @Test
    fun chainButtonsRespectEndsAndDisabledState() {
        val enabled = mutableStateOf(true)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                Column {
                    SingboxChainStepRow(
                        SingboxChainStepPresentation("First", "Step 1", "Remove", first = true, last = false),
                        onRemove = { events += "remove-first" },
                        onMoveUp = { events += "up-first" },
                        onMoveDown = { events += "down-first" },
                    )
                    SingboxChainStepRow(
                        SingboxChainStepPresentation(
                            "Last", "Step 2", "Remove", first = false, last = true, enabled = enabled.value,
                        ),
                        onRemove = { events += "remove-last" },
                        onMoveUp = { events += "up-last" },
                        onMoveDown = { events += "down-last" },
                        testTagPrefix = "last-",
                    )
                }
            }
        }
        rule.onNodeWithTag("last-up").assertIsEnabled().performClick()
        rule.onNodeWithTag("last-down").assertIsNotEnabled()
        rule.onNodeWithTag("last-remove").performClick()
        rule.runOnIdle { enabled.value = false }
        rule.onNodeWithTag("last-up").assertIsNotEnabled()
        rule.onNodeWithTag("last-remove").assertIsNotEnabled()
        assertEquals(listOf("up-last", "remove-last"), events)
    }

    @Test
    fun warpCardsAndGfVpnOverviewKeepDisabledAndOptionalContentSeparate() {
        var selected = 0
        var splitOpened = 0
        val warning = mutableStateOf(false)
        rule.setContent {
            OzeroTheme {
                Column {
                    WarpProfileCard("Default WARP", "endpoint", false, onSelect = { selected++ }, actions = {})
                    WarpProfileCard(
                        "Unavailable WARP", "other endpoint", true, onSelect = { selected++ },
                        enabled = false, role = Role.RadioButton, containerColor = Color.DarkGray,
                        detail = { Text("Additional detail") }, actions = { Text("Action") },
                    )
                    GfVpnSettingsOverview(
                        GfVpnOverviewLabels(
                            "Summary", "Available", if (warning.value) "Disconnect first" else null, "Split tunnel",
                        ),
                        splitTunnelEnabled = !warning.value,
                        onOpenSplitTunnel = { splitOpened++ },
                    ) { Text("Modes") }
                }
            }
        }
        rule.onNodeWithText("Default WARP").performClick()
        rule.onNodeWithText("Unavailable WARP").assertIsNotEnabled().assertIsSelected()
        rule.onNodeWithText("Additional detail").assertExists()
        rule.onNodeWithText("Split tunnel").performClick()
        rule.runOnIdle { warning.value = true }
        rule.onNodeWithText("Disconnect first").assertIsDisplayed()
        rule.onNodeWithText("Split tunnel").assertIsNotEnabled()
        assertEquals(1, selected)
        assertEquals(1, splitOpened)
    }
}
