package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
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
    private val advancedLabels = SingboxAdvancedLabels(
        title = "Advanced", sort = "Sort", latency = "Latency", name = "Name",
        dns = "DNS", dnsSummary = "Resolver", timeout = "Timeout", timeoutValue = { "$it s" },
        timeoutHint = "Limit", actions = "Actions", ping = "Probe", refresh = "Refresh",
        subscriptions = "Subscriptions", restoreHint = "Restore deleted groups", restore = "Restore",
        restoreTitle = "Restore groups?", restoreConfirm = "Confirm restore", cancel = "Cancel",
    )
    private var advanced by mutableStateOf(
        SingboxAdvancedState(
            sortByName = false, dnsPresetId = "cf", dnsOptions = listOf("cf" to "Cloudflare"),
            timeoutSeconds = 3, canEdit = true, canPing = false, canRefresh = false,
            commitTimeoutOnRelease = true,
        ),
    )

    private fun renderAdvanced(onTimeout: (Int) -> Unit = {}, onRestore: () -> Unit = {}) {
        rule.setContent {
            OzeroTheme {
                SingboxAdvancedScreen(
                    advanced, advancedLabels, onBack = {}, onSort = {}, onDns = {}, onTimeout = onTimeout,
                    onPing = {}, onRefresh = {}, onRestore = onRestore,
                )
            }
        }
    }

    @Test
    fun timeoutDragUpdatesTheLabelButSavesOnlyOnRelease() {
        val saved = mutableListOf<Int>()
        renderAdvanced(onTimeout = { saved += it })
        val slider = rule.onNodeWithTag("singbox_probe_timeout_slider").performScrollTo()
        rule.onNodeWithText("3 s").assertIsDisplayed()
        slider.performTouchInput {
            down(percentOffset(2f / 9f, 0.5f))
            moveTo(center)
            moveTo(centerRight)
        }
        rule.onNodeWithText("10 s").assertIsDisplayed()
        rule.runOnIdle { assertEquals(emptyList<Int>(), saved) }
        slider.performTouchInput { up() }
        rule.runOnIdle { assertEquals(listOf(10), saved) }
    }

    @Test
    fun timeoutCommittedOnReleaseIsSavedOnceAndFollowsExternalUpdates() {
        val saved = mutableListOf<Int>()
        renderAdvanced(onTimeout = { saved += it })
        rule.onNodeWithTag("singbox_probe_timeout_slider").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(8f) }
        rule.onNodeWithText("8 s").assertExists()
        rule.runOnIdle {
            assertEquals(listOf(8), saved)
            advanced = advanced.copy(timeoutSeconds = 5)
        }
        rule.onNodeWithText("5 s").assertExists()
        rule.runOnIdle { assertEquals(listOf(8), saved) }
    }

    @Test
    fun restoreChecksPermissionAgainWhileConfirmationIsOpen() {
        var restored = 0
        renderAdvanced(onRestore = { restored++ })
        val restore = rule.onNodeWithTag("singbox_restore_defaults_button")
        restore.performScrollTo().performClick()
        val confirm = rule.onNode(hasText("Restore") and hasAnyAncestor(isDialog()))
        confirm.assertIsEnabled()
        rule.runOnIdle { advanced = advanced.copy(canRestore = false) }
        confirm.assertIsNotEnabled()
        rule.runOnIdle {
            assertEquals(0, restored)
            advanced = advanced.copy(canRestore = true)
        }
        confirm.assertIsEnabled().performClick()
        confirm.assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(1, restored)
            advanced = advanced.copy(restoring = true)
        }
        restore.assertIsNotEnabled()
    }

    @Test
    fun savingLocalGroupKeepsItsDraftAndBlocksBackUntilEditingIsAllowed() {
        var editable by mutableStateOf(true)
        var name by mutableStateOf("Local")
        var visible by mutableStateOf(true)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                if (visible) {
                    SingboxSubscriptionEditorDialog(
                        name = name, url = "", labels = SingboxSubscriptionFieldLabels("Group name", "URL"),
                        title = "Edit group", confirmLabel = "Save", cancelLabel = "Cancel", error = null,
                        onNameChanged = { name = it }, onUrlChanged = { events += "url" },
                        onConfirm = { events += "save" },
                        onDismiss = {
                            visible = false
                            events += "dismiss"
                        },
                        confirmEnabled = editable, nameEnabled = editable,
                        urlEnabled = false, dismissEnabled = editable,
                    )
                }
            }
        }
        val field = rule.onNodeWithTag("singbox_add_group_name")
        field.assertIsEnabled().performTextReplacement("Renamed")
        rule.onNodeWithTag("singbox_add_group_url").assertIsNotEnabled()
        rule.runOnIdle { editable = false }
        field.assertIsNotEnabled()
        rule.onNodeWithText("Save").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").assertIsNotEnabled()
        pressBack()
        rule.onNodeWithText("Renamed").assertExists()
        rule.runOnIdle {
            assertEquals(emptyList<String>(), events)
            editable = true
        }
        field.assertIsEnabled()
        rule.onNodeWithText("Save").assertIsEnabled()
        rule.onNodeWithTag("singbox_add_group_url").assertIsNotEnabled()
        pressBack()
        field.assertDoesNotExist()
        rule.runOnIdle { assertEquals(listOf("dismiss"), events) }
    }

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
        rule.runOnIdle { state = state.copy(total = 0, pending = 0) }
        rule.onNodeWithText("1 / 4").assertDoesNotExist()
        rule.onNodeWithText("0 / 0").assertDoesNotExist()
        rule.runOnIdle { state = state.copy(total = 4, pending = 5) }
        rule.onNodeWithText("0 / 4").assertExists()
        rule.runOnIdle { state = state.copy(pending = 3) }
        rule.onNodeWithText("1 / 4").assertExists()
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
    fun insertingSubscriptionAboveViewportKeepsTheSameGroupAtTheTop() {
        val list = LazyListState()
        var ids by mutableStateOf((1..40).toList())
        rule.setContent {
            OzeroTheme {
                SingboxSettingsContent(
                    modifier = Modifier.height(180.dp).testTag("groups"),
                    listState = list, contentPadding = PaddingValues(horizontal = 8.dp), itemSpacing = 4.dp,
                    autoSelection = { Text("Auto") }, chain = { Text("Chain") },
                    groups = {
                        items(ids, key = { "group:$it" }) { Text("Server $it", Modifier.height(48.dp)) }
                    },
                )
            }
        }
        rule.onNodeWithTag("groups").performScrollToKey("group:20")
        val initialIndex = rule.runOnIdle {
            assertEquals("group:20", list.layoutInfo.visibleItemsInfo.first().key)
            val index = list.firstVisibleItemIndex
            ids = listOf(0) + ids
            index
        }
        rule.runOnIdle {
            assertEquals("group:20", list.layoutInfo.visibleItemsInfo.first().key)
            assertEquals(initialIndex + 1, list.firstVisibleItemIndex)
        }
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
