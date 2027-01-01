package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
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
import ru.ozero.app.ui.settings.engines.SingboxMainActions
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
class SingboxCountrySaveRaceComposeTest {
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
    fun oldSaveCannotOpenAnotherGroupUntilItsCompletionAndDoesNotSaveThatGroup() {
        val other = group.copy(id = "two", title = "Second", menuTag = "other-menu", excludedCountries = setOf("US"))
        state = state.copy(groups = listOf(group, other))
        delayCountrySave = true
        render()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").performClick().assertIsOff()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("other-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithText("Save").assertDoesNotExist()
        compose.runOnIdle { countryCompletion!!(true) }
        compose.onNodeWithTag("other-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-US").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle {
            assertEquals(listOf("countries:one:[]", "countries:two:[]"), events)
            countryCompletion!!(true)
        }
        compose.onNodeWithText("Save").assertDoesNotExist()
    }

    @Test
    fun failedSaveAfterFurtherEditingRetainsBothEditsForRetry() {
        delayCountrySave = true
        render()
        compose.onNodeWithTag("group-menu").performClick()
        compose.onNodeWithText("Excluded countries").performClick()
        compose.onNodeWithTag("singbox-country-DE").performClick().assertIsOff()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithTag("singbox-country-US").performClick().assertIsOn()
        compose.runOnIdle { countryCompletion!!(false) }
        compose.onNodeWithTag("singbox-country-DE").assertIsOff()
        compose.onNodeWithTag("singbox-country-US").assertIsOn()
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("countries:one:[]", "countries:one:[US]"), events)
            countryCompletion!!(true)
        }
        compose.onNodeWithText("Save").assertDoesNotExist()
    }
}
