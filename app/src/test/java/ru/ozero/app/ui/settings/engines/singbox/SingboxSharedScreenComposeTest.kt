package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.settings.engines.SingboxMainActions
import ru.ozero.app.ui.settings.engines.SingboxMainChainEntry
import ru.ozero.app.ui.settings.engines.SingboxMainGroup
import ru.ozero.app.ui.settings.engines.SingboxMainLabels
import ru.ozero.app.ui.settings.engines.SingboxMainMenuAction
import ru.ozero.app.ui.settings.engines.SingboxMainProfile
import ru.ozero.app.ui.settings.engines.SingboxMainScreen
import ru.ozero.app.ui.settings.engines.SingboxMainState
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxSharedScreenComposeTest {
    @get:Rule val compose = createComposeRule()

    private val events = mutableListOf<String>()
    private val group = SingboxMainGroup(
        id = "one", title = "Subscription", status = "Ready", expanded = true, failed = false,
        refreshing = false, pinging = false, hasRefreshSource = true, error = null,
        profiles = listOf(SingboxMainProfile(id = "a", title = "Alpha", testTag = "profile-a")),
        countryCodes = setOf("DE", "US"), excludedCountries = setOf("DE"), menuTag = "group-menu",
        extraActions = listOf(SingboxMainMenuAction("edit", "Edit subscription")),
    )
    private var state by mutableStateOf(
        SingboxMainState(
            groups = listOf(group), autoSelected = false, currentServer = null, chain = emptyList(),
            chainAddable = emptyList(), showChain = false, pinging = false, refreshing = false,
            canRefreshAll = true, showAddMenu = false, showAddGroup = false, addGroupName = "",
            addGroupUrl = "", addGroupError = null, showManualLinks = false, manualInput = "",
            manualGroupName = "", manualError = null, savingManual = false, showInsecureConfirmation = false,
            virtualizeProfiles = true,
        ),
    )
    private val labels = SingboxMainLabels(
        title = "Servers", autoTitle = "Auto", chainTitle = "Chain", chainSummary = "Summary",
        chainEmpty = "Empty chain", chainAdd = "Add step", chainRemove = "Remove step", ping = "Ping",
        refresh = "Refresh", delete = "Delete", noProfiles = "No profiles",
        addMenu = "Add", addSubscription = "Add subscription",
        addManual = "Add manual", addFile = "Add file", pingAll = "Ping all", refreshAll = "Refresh all",
        cancel = "Cancel", save = "Save", deleteTitle = "Delete subscription", deleteMessage = { "Delete $it?" },
        insecureTitle = "Insecure", insecureMessage = "Retry insecurely?", insecureConfirm = "Retry",
        probeTitle = "Probe", probeMessage = "Probe all?", probeConfirm = "Probe now", addGroupTitle = "Add group",
        addGroupConfirm = "Add", groupName = "Name", groupUrl = "URL", groupNamePlaceholder = "Name",
        manualName = "Manual", missingGroupMessage = "Subscription unavailable", groupAuto = "Group auto",
        excluded = "Excluded countries", pin = "Pin", unpin = "Unpin", groupSettings = "Settings",
    )
    private var countryCompletion: ((Boolean) -> Unit)? = null
    private var delayCountrySave = false
    private val actions = SingboxMainActions(
        back = {}, openAdvanced = {}, selectAuto = {}, selectProfile = { events += "select:$it" },
        toggleGroup = { events += "toggle:$it" }, refreshGroup = {}, pingGroup = {},
        deleteGroup = { events += "delete:$it" },
        cancelRefresh = { events += "cancel refresh" }, cancelPing = { events += "cancel ping" }, refreshAll = {},
        pingAll = { events += "ping all" },
        chainAdd = { events += "add:$it" }, chainRemove = { events += "remove:$it" },
        chainMove = { id, delta -> events += "move:$id:$delta" }, showAddMenu = {}, showAddGroup = {},
        addGroupName = {}, addGroupUrl = {}, confirmAddGroup = {}, showManualLinks = {}, manualInput = {},
        manualGroupName = {}, confirmManual = {}, importFile = {}, confirmInsecure = {},
        setExcludedCountries = { id, countries, complete ->
            events += "countries:$id:${countries.sorted()}"
            if (delayCountrySave) countryCompletion = complete else complete(true)
        },
        groupExtra = { id, action -> events += "extra:$id:$action" },
    )

    private fun render() {
        compose.setContent { OzeroTheme { SingboxMainScreen(state, labels, actions) } }
    }

    @Test
    fun bulkProbeFollowsPermissionEvenWhenSubscriptionsExist() {
        state = state.copy(pingAllEnabled = false)
        render()
        val ping = compose.onNodeWithTag("singbox_ping_all_button")
        ping.assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(pingAllEnabled = true) }
        ping.assertIsEnabled().performClick()
        compose.onNodeWithText("Probe all?").assertExists()
        compose.onNodeWithText("Probe now").performClick()
        compose.onNodeWithText("Probe all?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("ping all"), events) }
    }

    @Test
    fun openProbeConfirmationTracksRevokedAndRestoredPermission() {
        render()
        compose.onNodeWithTag("singbox_ping_all_button").performClick()
        compose.runOnIdle { state = state.copy(pingAllEnabled = false) }
        compose.onNodeWithText("Probe now").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(emptyList<String>(), events)
            state = state.copy(pingAllEnabled = true)
        }
        compose.onNodeWithText("Probe now").assertIsEnabled().performClick()
        compose.onNodeWithText("Probe all?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("ping all"), events) }
    }

    @Test
    fun countrySaveTracksPolicyChangesWhileDialogIsOpen() {
        render()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").performClick().assertIsOff()
        compose.runOnIdle { state = state.copy(groups = listOf(group.copy(policyEnabled = false))) }
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(emptyList<String>(), events)
            state = state.copy(groups = listOf(group))
        }
        compose.onNodeWithTag("singbox-country-DE").assertIsOff()
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("countries:one:[]"), events) }
    }

    @Test
    fun deletionPermissionIsRecheckedWhileConfirmationIsOpen() {
        render()
        compose.onNodeWithTag("singbox_delete_group_one").performClick()
        compose.runOnIdle { state = state.copy(groups = listOf(group.copy(deleteEnabled = false))) }
        compose.onNodeWithText("Delete").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(emptyList<String>(), events)
            state = state.copy(groups = listOf(group))
        }
        compose.onNodeWithText("Delete").assertIsEnabled().performClick()
        compose.onNodeWithText("Delete subscription").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("delete:one"), events) }
    }

    @Test
    fun chainStepCanMoveWithoutBeingRemovableAndUnavailableCandidatesStayDisabled() {
        val first = SingboxMainChainEntry("first", "First", testTagPrefix = "first-", removeEnabled = false)
        state = state.copy(
            showChain = true,
            chain = listOf(first, SingboxMainChainEntry("second", "Second")),
            chainAddable = listOf(
                SingboxMainChainEntry("blocked", "Unavailable", enabled = false),
                SingboxMainChainEntry("third", "Third"),
            ),
        )
        render()
        compose.onNodeWithTag("first-remove").assertIsNotEnabled()
        compose.onNodeWithTag("first-down").assertIsEnabled().performClick()
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_blocked").assertIsNotEnabled()
        compose.onNodeWithTag("singbox_chain_choice_third").assertIsEnabled().performClick()
        compose.onNodeWithTag("singbox_chain_choice_blocked").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("move:first:1", "add:third"), events) }
    }

    @Test
    fun chainControlsFollowPermissionChanges() {
        val first = SingboxMainChainEntry("first", "First", testTagPrefix = "first-")
        val second = SingboxMainChainEntry("second", "Second", testTagPrefix = "second-")
        val candidate = SingboxMainChainEntry("third", "Third")
        state = state.copy(
            showChain = true, chain = listOf(first, second), chainAddable = listOf(candidate), chainEnabled = false,
        )
        render()
        compose.onNodeWithTag("first-down").assertIsNotEnabled()
        compose.onNodeWithTag("first-remove").assertIsNotEnabled()
        compose.onNodeWithTag("singbox_chain_add").assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(chainEnabled = true) }
        compose.onNodeWithTag("first-down").assertIsEnabled().performClick()
        compose.onNodeWithTag("first-remove").assertIsEnabled().performClick()
        compose.onNodeWithTag("singbox_chain_add").assertIsEnabled().performClick()
        compose.onNodeWithTag("singbox_chain_choice_third").performClick()
        compose.runOnIdle { assertEquals(listOf("move:first:1", "remove:first", "add:third"), events) }
    }

    @Test
    fun openChainChoiceTracksRevokedAndRestoredPermission() {
        val candidate = SingboxMainChainEntry("third", "Third")
        state = state.copy(showChain = true, chainAddable = listOf(candidate))
        render()
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.runOnIdle { state = state.copy(chainEnabled = false) }
        compose.onNodeWithTag("singbox_chain_choice_third").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(emptyList<String>(), events)
            state = state.copy(chainEnabled = true)
        }
        compose.onNodeWithTag("singbox_chain_choice_third").assertIsEnabled().performClick()
        compose.onNodeWithTag("singbox_chain_choice_third").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("add:third"), events) }
    }

    @Test
    fun editingCountryDraftDuringSaveKeepsNewSelectionAfterEarlierSaveCompletes() {
        delayCountrySave = true
        render()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").performClick().assertIsOff()
        compose.onNodeWithText("Save").performClick().assertIsNotEnabled()
        compose.onNodeWithTag("singbox-country-US").performClick().assertIsOn()
        compose.runOnIdle { countryCompletion!!(true) }
        compose.onNodeWithTag("singbox-country-DE").assertIsOff()
        compose.onNodeWithTag("singbox-country-US").assertIsOn()
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("countries:one:[]", "countries:one:[US]"), events)
            countryCompletion!!(true)
        }
        compose.onNodeWithText("Save").assertDoesNotExist()
    }

    @Test
    fun failedSaveKeepsDraftAndPendingSavePreventsReopening() {
        delayCountrySave = true
        render()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").performClick().assertIsOff()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle { countryCompletion!!(false) }
        compose.onNodeWithTag("singbox-country-DE").assertIsOff()
        compose.onNodeWithText("Save").performClick()
        val old = countryCompletion!!
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithText("Save").assertDoesNotExist()
        compose.onNodeWithTag("singbox-country-DE").assertDoesNotExist()
        compose.runOnIdle {
            state = state.copy(groups = listOf(group.copy(excludedCountries = emptySet())))
            old(true)
        }
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOff()
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun acknowledgingSubscriptionErrorKeepsTheScrolledGroupInView() {
        val list = LazyListState()
        val host = SnackbarHostState()
        var notice by mutableStateOf<String?>(null)
        val groups = (1..20).map { group.copy(id = "$it", title = "Group $it", expanded = false) }
        state = state.copy(groups = groups, listTag = "servers")
        compose.setContent {
            OzeroTheme {
                SingboxMainScreen(
                    state, labels, actions, modifier = Modifier.height(400.dp),
                    listState = list, snackbarHostState = host,
                )
                LaunchedEffect(notice) {
                    notice?.let {
                        host.showSnackbar(it, actionLabel = "Dismiss", duration = SnackbarDuration.Indefinite)
                    }
                }
            }
        }
        compose.onNodeWithTag("servers").performScrollToKey("subscription:12")
        compose.runOnIdle {
            assertEquals("subscription:12", list.layoutInfo.visibleItemsInfo.first().key)
            notice = "Refresh failed"
        }
        compose.onNodeWithText("Refresh failed").assertExists()
        compose.onNodeWithText("Dismiss").performClick()
        compose.onNodeWithText("Refresh failed").assertDoesNotExist()
        compose.runOnIdle { assertEquals("subscription:12", list.layoutInfo.visibleItemsInfo.first().key) }
    }

    @Test
    fun selectedProfileSurvivesCollapsingInlineGroupAndReopeningInVirtualizedList() {
        val selected = group.copy(
            testTag = "group-one", toggleTag = "toggle-one", menuTag = null,
            profiles = listOf(group.profiles.single().copy(selected = true)),
        )
        state = state.copy(groups = listOf(selected), virtualizeProfiles = false, listTag = "servers")
        render()
        compose.onNodeWithTag("servers").performScrollToKey("subscription:one")
        compose.onNodeWithTag("group-one").assertExists()
        compose.onNodeWithTag("profile-a").assertIsSelected().performClick()
        compose.onNodeWithTag("toggle-one").performClick()
        compose.runOnIdle {
            assertEquals(listOf("select:a", "toggle:one"), events)
            state = state.copy(groups = listOf(selected.copy(expanded = false)))
        }
        compose.onNodeWithTag("profile-a").assertDoesNotExist()
        compose.onNodeWithTag("toggle-one").performClick()
        compose.runOnIdle { state = state.copy(groups = listOf(selected), virtualizeProfiles = true) }
        compose.onNodeWithTag("servers").performScrollToKey("profile:one:a")
        compose.onNodeWithTag("profile-a").assertIsSelected()
        compose.runOnIdle { assertEquals(listOf("select:a", "toggle:one", "toggle:one"), events) }
    }

    @Test
    fun groupProbeCanBeStoppedEvenWhenRefreshCannotBeCancelled() {
        state = state.copy(groups = listOf(group.copy(refreshing = true)), canCancelRefresh = false)
        render()
        compose.onNodeWithText("Subscription").assertExists()
        compose.onNodeWithTag("singbox-group-cancel-one").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(groups = listOf(group.copy(pinging = true))) }
        compose.onNodeWithTag("singbox-group-cancel-one").performClick()
        compose.runOnIdle { assertEquals(listOf("cancel ping"), events) }
    }

    @Test
    fun virtualizedProfilesAndGroupMenuDispatchTheirOwnActions() {
        render()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("profile:one:a")
        compose.onNodeWithTag("profile-a").performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("subscription:one")
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Edit subscription").performClick()
        compose.runOnIdle { assertEquals(listOf("select:a", "extra:one:edit"), events) }
    }

    @Test
    fun countryDraftCanBeDiscardedThenSavedForTheSameSubscription() {
        render()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("singbox-country-US").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn()
        compose.onNodeWithTag("singbox-country-US").assertIsOff().performClick()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle { assertEquals(listOf("countries:one:[DE, US]"), events) }
    }

    @Test
    fun missingSubscriptionDisablesDeletionAndNonCancellableRefreshHasNoCancelAction() {
        render()
        compose.onNodeWithTag("singbox_delete_group_one").performClick()
        compose.runOnIdle {
            state = state.copy(groups = emptyList(), refreshing = true, canCancelRefresh = false)
        }
        compose.onNodeWithText("Subscription unavailable").assertExists()
        compose.onNodeWithText("Delete").assertIsNotEnabled()
        compose.onNodeWithTag("singbox_cancel_refresh_button").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            state = state.copy(groups = listOf(group.copy(refreshing = true)), canCancelRefresh = true)
        }
        compose.onNodeWithTag("singbox-group-cancel-one").performClick()
        compose.runOnIdle { assertEquals(listOf("cancel refresh"), events) }
    }

    @Test
    fun disabledSubscriptionControlsDoNotAllowSelectionOrRefresh() {
        state = state.copy(
            groups = listOf(
                group.copy(
                    policyEnabled = false, refreshEnabled = false, deleteEnabled = false,
                    profiles = listOf(group.profiles.single().copy(enabled = false, pinEnabled = false)),
                ),
            ),
        )
        render()
        compose.onNodeWithTag("singbox-group-auto-one").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Refresh").assertIsNotEnabled()
        compose.onNodeWithTag("singbox_delete_group_one").assertIsNotEnabled()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("profile:one:a")
        compose.onNodeWithTag("profile-a").assertIsNotEnabled()
        compose.onNodeWithTag("singbox-profile-menu-a").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<String>(), events) }
    }
}
