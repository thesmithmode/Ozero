package ru.ozero.app.ui.strategy

import android.app.Application
import android.content.res.Configuration
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedStrategyControlsComposeTest : StrategyScreenFixture() {
    @Test
    fun completedUnmeasuredResultDoesNotClaimZeroOfZeroAndRetriedResultShowsItsActualMeasurements() {
        SharedStrategyResultRetryChecks(compose) { content ->
            compose.setContent { OzeroTheme { content() } }
        }.resultRetry(scaffoldLabels, ::update)
    }

    @Test
    fun scaffoldHonorsHostActionAvailabilityAndRetargetsEnabledActions() {
        val events = mutableListOf<String>()
        val presentation = mutableStateOf(
            StrategyResultPresentation(false, false, false, "Unavailable"),
        )
        val enabled = mutableStateOf(false)
        compose.setContent {
            OzeroTheme {
                SharedStrategyTestScaffold(
                    isRunning = false,
                    strategies = listOf(StrategyResult("candidate")),
                    savedStrategies = emptyList(), evolutionState = null, runSummary = "", settings = null,
                    labels = scaffoldLabels, onBack = {}, onShowSheet = { events += "$it" },
                    onModeChange = null, onRunToggle = { events += "run" },
                    onApply = { events += "apply:$it" }, onToggleSave = { events += "save:$it" },
                    runEnabled = enabled.value, domainListsEnabled = enabled.value,
                    resultPresentation = mapOf("candidate" to presentation.value),
                )
            }
        }
        tag("scan_mode_selector").assertDoesNotExist()
        tag("strategy_settings_btn").assertDoesNotExist()
        tag("domain_lists_btn").assertIsNotEnabled()
        tag("strategy_test_start_btn").assertIsNotEnabled()
        tag("strategy_apply_0").assertDoesNotExist()
        tag("strategy_save_0").assertDoesNotExist()
        compose.onNodeWithText("Unavailable").assertIsDisplayed()
        update {
            enabled.value = true
            presentation.value = StrategyResultPresentation(true, false, false, "Save failed")
        }
        tag("strategy_apply_0").assertIsNotEnabled()
        tag("strategy_save_0").assertIsNotEnabled()
        compose.onNodeWithText("Save failed").assertIsDisplayed()
        update { presentation.value = StrategyResultPresentation(true, true, true, null) }
        compose.onNodeWithText("Save failed").assertDoesNotExist()
        click("domain_lists_btn")
        click("strategy_test_start_btn")
        click("strategy_apply_0")
        click("strategy_save_0")
        assertEquals(listOf("DomainLists", "run", "apply:candidate", "save:candidate"), events)
    }

    @Test
    fun evolutionWinnerActionsFollowEachCommandsAvailabilityAndRecoverAfterError() {
        val events = mutableListOf<String>()
        val presentation = mutableStateOf(
            mapOf(
                "first" to StrategyResultPresentation(false, true, true, "Save failed"),
                "second" to StrategyResultPresentation(true, true, false, null),
            ),
        )
        compose.setContent {
            OzeroTheme {
                SharedStrategyTestScaffold(
                    isRunning = false, strategies = emptyList(), savedStrategies = emptyList(),
                    evolutionState = EvolutionUiState(topChromosomes = listOf("first" to 0.9, "second" to 0.8)),
                    runSummary = "", settings = StrategyTestSettings(evolutionMode = true),
                    labels = scaffoldLabels, onBack = {}, onShowSheet = {}, onModeChange = {}, onRunToggle = {},
                    onApply = { events += "apply:$it" }, onToggleSave = { events += "save:$it" },
                    resultPresentation = presentation.value,
                )
            }
        }
        tag("evolution_apply_0").assertIsNotEnabled()
        tag("evolution_save_0").assertIsNotEnabled()
        tag("evolution_apply_1").assertIsEnabled()
        tag("evolution_save_1").assertIsNotEnabled()
        compose.onNodeWithText("Save failed").assertIsDisplayed()
        click("evolution_apply_1")
        update { presentation.value = mapOf("first" to StrategyResultPresentation(true, false, true, null)) }
        compose.onNodeWithText("Save failed").assertDoesNotExist()
        tag("evolution_apply_0").assertIsNotEnabled()
        click("evolution_save_0")
        click("evolution_save_1")
        assertEquals(listOf("apply:second", "save:first", "save:second"), events)
    }

    @Test
    fun savedSheetDisablesMutationsAndActiveApplyUntilHostAllowsThem() {
        val editable = mutableStateOf(false)
        val active = mutableStateOf<String?>("first command")
        val events = mutableListOf<String>()
        compose.setContent {
            OzeroTheme {
                SharedSavedStrategiesSheet(
                    onDismiss = {}, labels = savedLabels,
                    strategies = listOf(SavedStrategy("first", "first command")),
                    usageHistory = null, currentNetworkId = null,
                    onApply = { events += "apply:$it" }, onDelete = { events += "delete:$it" },
                    onPin = { id, pinned -> events += "pin:$id:$pinned" },
                    onEdit = { _, receipt -> receipt(true) },
                    onAddManual = { _, _, receipt -> receipt(SavedStrategyAddResult.SAVED) },
                    editable = editable.value, activeCommand = active.value, actionError = "Read only",
                )
            }
        }
        compose.onNodeWithText("Read only").assertIsDisplayed()
        compose.onNodeWithText("▼ History").assertDoesNotExist()
        compose.onNodeWithText("Unverified").assertDoesNotExist()
        listOf("add_manual_button", "saved_edit_first", "saved_pin_first", "saved_apply_first", "saved_delete_first")
            .forEach { tag(it).assertIsNotEnabled() }
        update { editable.value = true }
        tag("saved_apply_first").assertIsNotEnabled()
        tag("saved_pin_first").assertIsEnabled()
        update { active.value = null }
        click("saved_apply_first")
        click("saved_pin_first")
        click("saved_delete_first")
        assertEquals(listOf("apply:first command", "pin:first:true", "delete:first"), events)
    }

    @Test
    fun savedActionsDescribeOnlyTheirVisibleNonblankOwnerNames() {
        fun pinLabel(tag: String): String = compose.activity.createConfigurationContext(
            Configuration(compose.activity.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) },
        ).getString(R.string.saved_strategy_pin)
        assertEquals("تثبيت", pinLabel("ar-SA"))
        assertEquals("Pin", pinLabel("en-US"))

        val records = listOf(
            SavedStrategy("morning", "ordinary note one", "Morning plan", isPinned = true),
            SavedStrategy("evening", "ordinary note two", "Evening plan"),
            SavedStrategy("blank", "ordinary note three", "", isPinned = true),
            SavedStrategy("unnamed", "ordinary note four"),
        )
        compose.setContent {
            OzeroTheme {
                SharedSavedStrategiesSheet(
                    onDismiss = {}, labels = savedLabels, strategies = records,
                    usageHistory = null, currentNetworkId = null,
                    onApply = { error("Unexpected activation") }, onDelete = { error("Unexpected activation") },
                    onPin = { _, _ -> error("Unexpected activation") },
                    onEdit = { _, _ -> error("Unexpected activation") },
                    onAddManual = { _, _, _ -> error("Unexpected activation") },
                )
            }
        }
        val expected = listOf(
            Triple("morning", "Edit: Morning plan", "Unpin"),
            Triple("evening", "Edit: Evening plan", "Pin"),
            Triple("blank", "Edit", "Unpin"),
            Triple("unnamed", "Edit", "Pin"),
        )
        expected.forEach { (id, edit, pin) ->
            tag("saved_edit_$id").performScrollTo().assertIsDisplayed().assertContentDescriptionEquals(edit)
            tag("saved_pin_$id").assertIsDisplayed().assertContentDescriptionEquals(pin)
        }
    }

    @Test
    fun limitedEditorRetainsInputAfterSaveFailureAndClosesOnRetry() {
        val attempts = mutableListOf<Pair<String, String>>()
        var saved = false
        compose.setContent {
            OzeroTheme {
                SharedSavedStrategiesSheet(
                    onDismiss = {}, labels = savedLabels, strategies = emptyList(), usageHistory = null,
                    currentNetworkId = null, onApply = {}, onDelete = {}, onPin = { _, _ -> },
                    onEdit = { _, receipt -> receipt(true) }, onAddManual = { name, command, receipt ->
                        attempts += name to command
                        receipt(if (saved) SavedStrategyAddResult.SAVED else SavedStrategyAddResult.FAILED)
                    },
                    editorLimits = StrategyEditorLimits(name = 4, command = 5),
                )
            }
        }
        click("add_manual_button")
        tag("saved_strategy_confirm").assertIsNotEnabled()
        tag("saved_strategy_name").performTextReplacement("name")
        tag("saved_strategy_name").performTextReplacement("names")
        tag("saved_strategy_name").assertTextContains("name")
        compose.onNodeWithText("names").assertDoesNotExist()
        tag("saved_strategy_command").performTextReplacement("valid")
        tag("saved_strategy_command").performTextReplacement("longer")
        tag("saved_strategy_command").assertTextContains("valid")
        compose.onNodeWithText("longer").assertDoesNotExist()
        click("saved_strategy_confirm")
        tag("saved_strategy_confirm").assertIsEnabled()
        tag("saved_strategy_command").assertTextContains("valid")
        update { saved = true }
        click("saved_strategy_confirm")
        tag("saved_strategy_confirm").assertDoesNotExist()
        assertEquals(listOf("name" to "valid", "name" to "valid"), attempts)
    }

    @Test
    fun duplicateAddShowsCommandErrorOnlyAfterConfirmedRejectionAndClearsOnChange() {
        var receipt: ((SavedStrategyAddResult) -> Unit)? = null
        compose.setContent {
            OzeroTheme {
                SharedSavedStrategiesSheet(
                    onDismiss = {}, labels = savedLabels,
                    strategies = listOf(SavedStrategy("first", "existing")), usageHistory = null,
                    currentNetworkId = null, onApply = {}, onDelete = {}, onPin = { _, _ -> },
                    onEdit = { _, done -> done(true) }, onAddManual = { _, _, done -> receipt = done },
                )
            }
        }
        val error = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
        click("add_manual_button")
        tag("saved_strategy_command").performTextReplacement("existing")
        click("saved_strategy_confirm")
        tag("saved_strategy_command").assert(!error)
        update { receipt!!(SavedStrategyAddResult.FAILED) }
        tag("saved_strategy_command").assert(!error)
        click("saved_strategy_confirm")
        update { receipt!!(SavedStrategyAddResult.DUPLICATE) }
        tag("saved_strategy_command").assert(error)
        tag("saved_strategy_command").performTextReplacement("new")
        tag("saved_strategy_command").assert(!error)
    }

    private val scaffoldLabels = StrategyScaffoldLabels(
        title = "Scan", back = "Back", domainLists = "Domains", savedStrategies = "Saved",
        fast = "Fast", deep = "Deep", start = "Start", stop = "Stop", save = "Save", apply = "Apply",
        candidateBuilding = "Building", initialPopulation = "Initial", generation = { a, b -> "$a/$b" },
        finished = "Finished", stagnating = "Stagnating", population = "Population",
        settingsTitle = "Test settings",
    )

    private val savedLabels = StrategySavedLabels(
        savedTitle = "Saved", addButton = "Add", empty = "Empty", historyTitle = "History",
        historyEmpty = "Empty history", commandEmpty = "Required", addTitle = "Add strategy", editTitle = "Edit",
        renameHint = "Name", commandHint = "Command", save = "Save", cancel = "Cancel", pin = "Pin",
        unpin = "Unpin", apply = "Apply", delete = "Delete", unverified = "Unverified",
        stale = { "Stale $it" }, fresh = { "Fresh $it" }, bestOnNetwork = "Current", bestOtherNetwork = "Other",
        justNow = "Now", minutesAgo = { "$it minutes" }, hoursAgo = { "$it hours" }, daysAgo = { "$it days" },
    )
}
