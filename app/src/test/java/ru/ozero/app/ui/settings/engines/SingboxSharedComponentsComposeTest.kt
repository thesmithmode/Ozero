package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxSharedComponentsComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val labels = SingboxAdvancedActionLabels("Actions", "Probe", "Stop", "Retry", "Refresh")

    @Test
    fun actionsRespectProfileAvailabilityAndEditAccess() {
        var state by mutableStateOf(SingboxAdvancedActionState(false, true, false, false, 0, 0, null, false))
        var probes = 0
        var stops = 0
        var refreshes = 0
        rule.setContent {
            OzeroTheme {
                Column {
                    SingboxAdvancedActions(
                        state, labels, ButtonDefaults.outlinedButtonColors(),
                        onProbe = { probes++ }, onStop = { stops++ }, onRefresh = { refreshes++ },
                    )
                }
            }
        }
        rule.onNodeWithTag("singbox_adv_ping_all").assertDoesNotExist()
        rule.onNodeWithTag("singbox_adv_refresh_all").assertIsNotEnabled()
        rule.runOnIdle { state = state.copy(showProbe = true) }
        rule.onNodeWithTag("singbox_adv_ping_all").assertIsEnabled().performClick()
        rule.onNodeWithTag("singbox_adv_refresh_all").assertIsNotEnabled()
        rule.runOnIdle { state = state.copy(canRefresh = true) }
        rule.onNodeWithTag("singbox_adv_refresh_all").assertIsEnabled().performClick()
        rule.runOnIdle { state = state.copy(canEdit = false) }
        rule.onNodeWithTag("singbox_adv_ping_all").assertIsNotEnabled()
        rule.onNodeWithTag("singbox_adv_refresh_all").assertIsNotEnabled()
        rule.runOnIdle {
            assertEquals(1, probes)
            assertEquals(0, stops)
            assertEquals(1, refreshes)
        }
    }

    @Test
    fun activeProbeAndCleanupRemainStoppableAndShowErrors() {
        var state by mutableStateOf(SingboxAdvancedActionState(false, false, true, false, 4, 3, "Failure", false))
        var probes = 0
        var stops = 0
        rule.setContent {
            OzeroTheme {
                Column {
                    SingboxAdvancedActions(
                        state, labels, ButtonDefaults.outlinedButtonColors(),
                        onProbe = { probes++ }, onStop = { stops++ }, onRefresh = {},
                    )
                }
            }
        }
        rule.onNodeWithText("Stop").assertExists()
        rule.onNodeWithText("1 / 4").assertExists()
        rule.onNodeWithText("Failure").assertExists()
        rule.onNodeWithTag("singbox_adv_ping_all").assertIsEnabled().performClick()
        rule.runOnIdle { state = state.copy(running = false, cleanupPending = true) }
        rule.onNodeWithText("Retry").assertExists()
        rule.onNodeWithText("1 / 4").assertDoesNotExist()
        rule.onNodeWithText("Failure").assertExists()
        rule.onNodeWithTag("singbox_adv_ping_all").assertIsEnabled().performClick()
        rule.runOnIdle { state = state.copy(cleanupPending = false) }
        rule.onNodeWithTag("singbox_adv_ping_all").assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(0, probes)
            assertEquals(2, stops)
        }
    }

    @Test
    fun sortAndDnsSelectionsDispatchAndReflectSavedValues() {
        var byName by mutableStateOf(false)
        var dns by mutableStateOf("system")
        var enabled by mutableStateOf(true)
        val sorts = mutableListOf<Boolean>()
        val presets = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                Column {
                    SingboxAdvancedSortSection("Sort", listOf(true to "Name", false to "Latency"), byName, enabled) {
                        sorts.add(it)
                        byName = it
                    }
                    SingboxAdvancedDnsSection(
                        "DNS", "Choose DNS", listOf("system" to "System", "cloud" to "Cloud"), dns, enabled,
                    ) {
                        presets.add(it)
                        dns = it
                    }
                }
            }
        }
        rule.onNodeWithTag("singbox-sort-latency").assertIsSelected()
        rule.onNodeWithTag("singbox-sort-name").assertIsNotSelected().performClick()
        rule.onNodeWithTag("singbox-sort-name").assertIsSelected()
        rule.onNodeWithText("Cloud").performClick()
        rule.runOnIdle {
            assertEquals(true, byName)
            assertEquals("cloud", dns)
            assertEquals(listOf(true), sorts)
            assertEquals(listOf("cloud"), presets)
            enabled = false
        }
        rule.onNodeWithTag("singbox-sort-name").assertIsNotEnabled()
        rule.onNodeWithTag("singbox-sort-latency").assertIsNotEnabled()
        rule.onNodeWithText("Cloud").assertIsNotEnabled()
    }

    @Test
    fun settingsContentUpdatesOptionalAndGroupSlots() {
        var expanded by mutableStateOf(true)
        rule.setContent {
            OzeroTheme {
                SingboxSettingsContent(
                    leading = if (expanded) ({ Text("Leading") }) else null,
                    autoSelection = { Text("Auto") },
                    chain = { Text("Chain") },
                    beforeGroups = { if (expanded) item("before") { Text("Before") } },
                    groups = { item("group") { Text(if (expanded) "Group A" else "Group B") } },
                    afterGroups = { if (expanded) item("after") { Text("After") } },
                    trailing = if (expanded) ({ Text("Trailing") }) else null,
                )
            }
        }
        listOf("Leading", "Auto", "Chain", "Before", "Group A", "After", "Trailing").forEach {
            rule.onNodeWithText(it).assertExists()
        }
        rule.runOnIdle { expanded = false }
        listOf("Leading", "Before", "Group A", "After", "Trailing").forEach {
            rule.onNodeWithText(it).assertDoesNotExist()
        }
        listOf("Auto", "Chain", "Group B").forEach { rule.onNodeWithText(it).assertExists() }
    }
}
