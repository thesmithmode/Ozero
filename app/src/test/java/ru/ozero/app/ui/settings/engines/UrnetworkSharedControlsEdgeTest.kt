package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkSharedControlsEdgeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun locationAvailabilityAndPrivacyIndicatorsFollowActualSelection() {
        val selected = mutableStateOf(false)
        val enabled = mutableStateOf(false)
        var choices = 0
        rule.setContent {
            OzeroTheme {
                Column {
                    UrnetworkLocationRow(
                        name = "Berlin", flag = "🇩🇪", providerCount = 7,
                        selected = selected.value, enabled = enabled.value,
                        isStable = false, isStrongPrivacy = true,
                        onClick = {
                            selected.value = true
                            choices++
                        },
                        modifier = Modifier.testTag("location"),
                    )
                    UrnetworkLocationRow(
                        name = "Best available", flag = "", providerCount = 0,
                        selected = !selected.value, onClick = { selected.value = false },
                        modifier = Modifier.testTag("automatic"),
                    )
                }
            }
        }
        rule.onNodeWithTag("location").assertIsNotEnabled()
        rule.onNodeWithTag("automatic").assertIsSelected()
        rule.onNodeWithText("🇩🇪").assertExists()
        rule.onNodeWithText("7").assertExists()
        rule.onNodeWithText("☁️").assertExists()
        rule.onNodeWithText("🕶️").assertExists()
        rule.runOnIdle { enabled.value = true }
        rule.onNodeWithTag("location").performClick().assertIsSelected()
        rule.runOnIdle { assertEquals(1, choices) }
        rule.onNodeWithTag("automatic").performClick().assertIsSelected()
    }

    @Test
    @Config(qualifiers = "w600dp-h1600dp-mdpi")
    fun locationAvailabilityShowsErrorsAndEnablesSelectionAfterRecovery() {
        val recovered = mutableStateOf(false)
        val selected = mutableStateOf("current")
        var bestSelections = 0
        rule.setContent {
            OzeroTheme {
                LazyColumn {
                    item {
                        UrnetworkLocationHeader(
                            state = UrnetworkLocationHeaderState(
                                title = "Locations", searchHint = "Search", query = "",
                                bestAvailable = "Best available", bestSelected = selected.value == "best",
                                bestEnabled = recovered.value, bestTestTag = "best",
                                next = "Next: Berlin", current = "Current: Paris",
                                status = if (recovered.value) "Available" else "Unavailable",
                                statusIsError = !recovered.value,
                                saveError = if (recovered.value) null else "Could not save location",
                            ),
                            onQueryChange = {},
                            onSelectBest = {
                                selected.value = "best"
                                bestSelections++
                            },
                        )
                    }
                    urnetworkLocationGroups(
                        listOf(
                            UrnetworkLocationGroupState(
                                "Cities",
                                listOf(
                                    UrnetworkLocationRowState(
                                        key = "berlin", name = "Berlin", flag = "", providerCount = 1,
                                        selected = selected.value == "berlin", enabled = recovered.value,
                                        testTag = "berlin", error = if (recovered.value) null else "No providers",
                                    ),
                                ),
                            ),
                            UrnetworkLocationGroupState("Empty group", emptyList()),
                        ),
                        onSelect = { selected.value = it },
                    )
                }
            }
        }
        rule.onNodeWithText("Current: Paris").assertExists()
        rule.onNodeWithText("Next: Berlin").assertExists()
        rule.onNodeWithText("Unavailable").assertExists()
        rule.onNodeWithText("Could not save location").assertExists()
        rule.onNodeWithText("No providers").assertExists()
        rule.onNodeWithText("Empty group").assertDoesNotExist()
        rule.onNodeWithTag("best").assertIsNotEnabled()
        rule.onNodeWithTag("berlin").assertIsNotEnabled().assertIsNotSelected()
        rule.runOnIdle { recovered.value = true }
        rule.onNodeWithText("Available").assertExists()
        rule.onNodeWithText("Could not save location").assertDoesNotExist()
        rule.onNodeWithText("No providers").assertDoesNotExist()
        rule.onNodeWithTag("berlin").performClick().assertIsSelected()
        rule.onNodeWithTag("best").assertIsNotSelected().performClick().assertIsSelected()
        rule.onNodeWithTag("berlin").assertIsNotSelected()
        rule.runOnIdle { assertEquals(1, bestSelections) }
    }

    @Test
    fun modeAndPrivacyControlsRespectDisabledAndSelectableStates() {
        val mode = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val enabled = mutableStateOf(false)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val fixedLabel = app.getString(R.string.urnetwork_fixed_ip_size)
        val privacyLabel = app.getString(R.string.urnetwork_enhanced_anonymization)
        val changes = mutableListOf<Pair<String, Boolean>>()
        rule.setContent {
            OzeroTheme {
                UrnetworkModeSection(
                    selected = mode.value,
                    fixedIp = fixed.value,
                    allowDirect = direct.value,
                    labels = UrnetworkModeLabels(
                        "Mode", listOf("auto" to "Auto", "quality" to "Quality", "speed" to "Speed"),
                        "Choose mode", fixedLabel, privacyLabel,
                    ),
                    onSelect = { mode.value = it },
                    onToggleFixedIp = {
                        fixed.value = it
                        changes += "fixed" to it
                    },
                    onToggleAllowDirect = {
                        direct.value = it
                        changes += "direct" to it
                    },
                    enabled = enabled.value,
                )
            }
        }
        rule.onNodeWithText("Quality").assertIsNotEnabled()
        val fixedToggle = rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_fixed_ip")))
        val privacyToggle = rule.onNode(
            isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_enhanced_anonymization")),
        )
        fixedToggle.assertContentDescriptionEquals(fixedLabel).assertIsNotEnabled().assertIsOff()
        privacyToggle.assertContentDescriptionEquals(privacyLabel).assertIsNotEnabled().assertIsOn()
        assertEquals(false, nativeToggleClick(fixedToggle))
        assertEquals(false, nativeToggleClick(privacyToggle))
        rule.runOnIdle {
            assertEquals(emptyList<Pair<String, Boolean>>(), changes)
            enabled.value = true
        }
        rule.onNodeWithText("Quality").performClick().assertIsSelected()
        assertEquals(true, nativeToggleClick(fixedToggle.assertIsOff()))
        fixedToggle.assertIsOn()
        privacyToggle.assertIsOn()
        assertEquals(true, nativeToggleClick(privacyToggle))
        privacyToggle.assertIsOff()
        fixedToggle.assertIsOn()
        rule.runOnIdle {
            assertEquals("quality", mode.value)
            assertEquals(true, fixed.value)
            assertEquals(true, direct.value)
            assertEquals(listOf("fixed" to true, "direct" to true), changes)
        }
    }

    private fun nativeToggleClick(toggle: SemanticsNodeInteraction): Boolean {
        val node = toggle.fetchSemanticsNode()
        return rule.runOnIdle {
            val provider = checkNotNull((node.root as ViewRootForTest).view.accessibilityNodeProvider)
            val info = checkNotNull(provider.createAccessibilityNodeInfo(node.id))
            assertEquals(true, info.isCheckable)
            provider.performAction(node.id, AccessibilityNodeInfo.ACTION_CLICK, null)
        }
    }

    @Test
    @Config(qualifiers = "w600dp-h1600dp-mdpi")
    fun sharedSettingsCardShowsAndClearsDesktopSaveAndOpenErrors() {
        val saveError = mutableStateOf(false)
        val openError = mutableStateOf(false)
        var checks = 0
        var selectedMode = "auto"
        rule.setContent {
            OzeroTheme {
                UrnetworkSettingsCard(
                    state = UrnetworkSettingsState(
                        provide = null, trafficTitle = "Traffic", trafficValue = "0 B",
                        modeLabels = UrnetworkModeLabels(
                            "Mode", listOf("auto" to "Auto", "speed" to "Speed"),
                            "Choose mode", "Fixed IP", "Anonymous",
                        ),
                        selectedMode = "auto", fixedIp = false, allowDirect = false,
                        modeError = if (saveError.value) "Mode unavailable" else null,
                        checkIpLabel = "Check IP", checkIpTag = "check_ip",
                        checkIpError = if (openError.value) "IP check failed" else null,
                    ),
                    actions = UrnetworkSettingsActions(
                        selectMode = {
                            selectedMode = it
                            saveError.value = it == "speed"
                        },
                        toggleFixedIp = {}, toggleAllowDirect = {},
                        checkIp = { openError.value = ++checks == 1 },
                    ),
                )
            }
        }
        rule.onNodeWithText("Mode unavailable").assertDoesNotExist()
        rule.onNodeWithText("IP check failed").assertDoesNotExist()
        rule.onNodeWithText("Speed").performClick()
        rule.onNodeWithTag("check_ip").performClick()
        rule.onNodeWithText("Mode unavailable").assertExists()
        rule.onNodeWithText("IP check failed").assertExists()
        rule.onNodeWithText("Auto").performClick()
        rule.onNodeWithTag("check_ip").performClick()
        rule.onNodeWithText("Mode unavailable").assertDoesNotExist()
        rule.onNodeWithText("IP check failed").assertDoesNotExist()
        rule.runOnIdle {
            assertEquals("auto", selectedMode)
            assertEquals(2, checks)
        }
    }

    @Test
    fun balanceLegendAndRowsRemainPresentAtZeroAndWithPendingTraffic() {
        val used = mutableStateOf(0L)
        val pending = mutableStateOf(0L)
        val available = mutableStateOf(0L)
        rule.setContent {
            OzeroTheme {
                UrnetworkBalanceFrame("Balance") {
                    UrnetworkTrafficProgressBar(
                        used.value, pending.value, available.value, used.value + pending.value + available.value,
                        "Used", "Pending", "Available",
                    )
                    UrnetworkBalanceRow("Available", "${available.value} B", highlight = true)
                    UrnetworkBalanceRow("Used", "${used.value} B")
                }
            }
        }
        rule.onAllNodesWithText("0 B").assertCountEquals(2)
        rule.onAllNodesWithText("Available").assertCountEquals(2)
        rule.runOnIdle {
            used.value = 10
            pending.value = 5
            available.value = 15
        }
        rule.onNodeWithText("15 B").assertExists()
        rule.onNodeWithText("10 B").assertExists()
        rule.onNodeWithText("Pending").assertExists()
    }
}
