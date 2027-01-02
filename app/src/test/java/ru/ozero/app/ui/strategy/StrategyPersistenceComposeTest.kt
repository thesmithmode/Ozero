package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.di.StrategyBackupProviderImpl
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.TunnelController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyPersistenceComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule val folder = TemporaryFolder()

    private val storageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repository by lazy {
        SettingsRepositoryImpl(
            PreferenceDataStoreFactory.create(scope = storageScope) {
                folder.root.resolve("settings.preferences_pb")
            },
            mockk(),
        )
    }
    private val tunnel = TunnelController()
    private val defaults = listOf(DomainList("default", "Default", listOf("one.example"), false, true))
    private lateinit var model: StrategyTestViewModel
    private lateinit var winner: StrategyResult
    private lateinit var other: StrategyResult
    private val favorites by lazy { FileSavedStrategyStore(folder.root) }
    private val domains by lazy { FileDomainListStore(folder.root) }
    private val results by lazy { FileStrategyResultsStore(folder.root) }
    private val preferences by lazy { SharedPrefsStrategyTestSettingsStore(compose.activity) }
    private val history by lazy { FileUsageHistoryStore(folder.root) }

    private fun render() {
        val assets = AssetStrategyAssetSource(compose.activity)
        val commands = assets.loadStrategies().groupingBy { it }.eachCount().filterValues { it == 1 }.keys
            .sortedBy { it.length }
        winner = StrategyResult(commands[0], 3, 4, 4, true, 37, "one.example")
        other = StrategyResult(commands[1], 0, 4, 4, true, 0, "two.example", "probe failed")
        results.save(listOf(other, winner, StrategyResult("removed candidate", 4, 4, 4, true)))
        preferences.save(StrategyTestSettings(evolutionMode = false))
        history.record(winner.command, "Previous selection")
        compose.runOnUiThread {
            model = StrategyTestViewModel(
                context = compose.activity.applicationContext,
                repository = repository,
                assetSource = assets,
                resultsStore = results,
                settingsStore = preferences,
                domainListManager = DomainListManager(domains, defaults),
                savedStrategyStore = favorites,
                byeDpiEngine = mockk(),
                probeFactory = { _, _ -> error("Unexpected network probe") },
                tunnelController = tunnel,
                evolutionResources = mockk(),
                networkProfileDetector = mockk(),
                usageHistoryStore = history,
            ).also { it.ioDispatcher = Dispatchers.Main.immediate }
        }
        compose.setContent {
            OzeroTheme { StrategyTestScreen(onBack = {}, viewModel = model) }
        }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            model.usageHistory.value.isNotEmpty()
        }
        compose.waitForIdle()
    }

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        storageScope.cancel()
    }

    private fun click(tag: String) {
        compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
        compose.waitForIdle()
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    @Test
    fun restoredResultsIgnoreRemovedCommandsAndSurviveBothStartErrors() {
        render()
        assertEquals(listOf(winner, other), model.strategies.value.take(2))
        assertFalse(model.strategies.value.any { it.command == "removed candidate" })
        compose.onNodeWithText("4/4 · avg 37 ms · one.example").assertIsDisplayed()
        compose.onNodeWithText("4/4 · two.example · probe failed").assertIsDisplayed()
        compose.onNodeWithText("3/4 · 75%").assertIsDisplayed()
        compose.onNodeWithText("0/4 · 0%").assertIsDisplayed()
        val previous = results.load()
        tunnel.onProbing()
        click("strategy_test_start_btn")
        text(R.string.strategy_test_vpn_running_error).assertIsDisplayed()
        text(R.string.strategy_test_error_close).performClick()
        tunnel.reset()
        click("strategy_test_start_btn")
        text(R.string.strategy_test_no_sites).assertIsDisplayed()
        text(R.string.strategy_test_error_close).performClick()
        compose.onNodeWithTag("strategy_test_error_dialog").assertDoesNotExist()
        assertNull(model.errorMessage.value)
        assertFalse(model.isRunning.value)
        assertEquals(previous, results.load())
        compose.onNodeWithText("3/4 · 75%").assertIsDisplayed()
    }

    @Test
    fun applyingNamedResultUpdatesDataStoreAndPersistsHistoryIndependentlyOfFavorites() {
        render()
        runBlocking { repository.setByedpiUseUiMode(true) }
        click("strategy_save_1")
        val item = favorites.load().single()
        click("saved_strategies_btn")
        click("saved_edit_" + item.id)
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("Selected result")
        text(R.string.saved_strategy_save).performClick()
        click("saved_apply_" + item.id)
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            model.usageHistory.value.size == 2
        }
        val persisted = runBlocking { repository.settings.first() }
        assertEquals(other.command, persisted.byedpiWinningArgs)
        assertFalse(persisted.byedpiUseUiMode)
        click("saved_delete_" + item.id)
        val entries = history.load()
        assertTrue(favorites.load().isEmpty())
        assertEquals(listOf(other.command, winner.command), entries.map { it.command })
        assertEquals(listOf("Selected result", "Previous selection"), entries.map { it.name })
    }

    @Test
    fun savedCommandSurvivesPinAndEditAndDeletionLeavesUsageIntact() {
        render()
        click("strategy_save_1")
        val item = favorites.load().single()
        assertEquals(other.command, item.command)
        click("saved_strategies_btn")
        click("saved_pin_" + item.id)
        assertTrue(favorites.load().single().isPinned)
        click("saved_edit_" + item.id)
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement("Updated")
        fields[1].performTextReplacement(winner.command)
        text(R.string.saved_strategy_save).performClick()
        compose.onNodeWithText("Updated").assertIsDisplayed()
        assertEquals(item.copy(name = "Updated", command = winner.command, isPinned = true), favorites.load().single())
        click("saved_delete_" + item.id)
        text(R.string.saved_strategies_empty).assertIsDisplayed()
        assertTrue(favorites.load().isEmpty())
        assertEquals(winner.command, history.load().single().command)
    }

    @Test
    fun nameOnlyEditPreservesDurableRestoredFieldsWhileTheExistingModelStillShowsOldData() {
        val committed = restoreWhileModelShowsPreviousLabel()
        click("saved_strategies_btn")
        click("saved_edit_fixture")
        compose.onNodeWithTag("saved_strategy_command").assertTextContains("previous label")
        compose.onNodeWithTag("saved_strategy_name").performTextReplacement("Renamed")
        click("saved_strategy_confirm")

        assertEquals(listOf(committed.copy(name = "Renamed")), favorites.load())
        assertEquals(favorites.load(), model.savedStrategies.value)
        compose.onNodeWithTag("saved_strategy_confirm").assertDoesNotExist()
    }

    @Test
    fun unchangedSaveReadsRestoredRecordWithoutRewritingAnyBytes() {
        val committed = restoreWhileModelShowsPreviousLabel(previousTitle = "Previous title")
        val file = folder.root.resolve("saved_strategies.json")
        val before = file.readBytes()
        click("saved_strategies_btn")
        click("saved_edit_fixture")
        compose.onNodeWithTag("saved_strategy_command").assertTextContains("previous label")
        compose.onNodeWithTag("saved_strategy_name").assertTextContains("Previous title")
        compose.onNodeWithTag("saved_strategy_confirm").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertTrue(before.contentEquals(file.readBytes()))
        assertEquals(listOf(committed), favorites.load())
        assertEquals(favorites.load(), model.savedStrategies.value)
        compose.onNodeWithTag("saved_strategy_confirm").assertDoesNotExist()
    }

    @Test
    fun commandOnlyEditPreservesRestoredTitleWhileTheExistingModelStillShowsOldData() {
        val committed = restoreWhileModelShowsPreviousLabel(previousTitle = "Previous title")
        click("saved_strategies_btn")
        click("saved_edit_fixture")
        compose.onNodeWithTag("saved_strategy_name").assertTextContains("Previous title")
        compose.onNodeWithTag("saved_strategy_command").performTextReplacement("new label")
        click("saved_strategy_confirm")

        assertEquals(listOf(committed.copy(command = "new label")), favorites.load())
        assertEquals(favorites.load(), model.savedStrategies.value)
        compose.onNodeWithTag("saved_strategy_confirm").assertDoesNotExist()
    }

    private fun restoreWhileModelShowsPreviousLabel(previousTitle: String = "Original"): SavedStrategy {
        val restored = SavedStrategy("fixture", "restored label", "Original", isPinned = true, addedAt = 1)
        favorites.save(listOf(restored))
        val provider = StrategyBackupProviderImpl(preferences, domains, favorites)
        val backup = runBlocking { provider.export() }
        favorites.update { listOf(restored.copy(name = previousTitle, command = "previous label")) }
        render()
        compose.waitUntil(10_000) { model.savedStrategies.value.singleOrNull()?.command == "previous label" }

        runBlocking { provider.import(backup) }
        val committed = favorites.load().single()
        assertEquals(restored.command, committed.command)
        assertEquals("previous label", model.savedStrategies.value.single().command)
        assertEquals(previousTitle, model.savedStrategies.value.single().name)
        return committed
    }

    @Test
    fun resetRestoresBuiltInActivationAndPreservesCustomListUntilExplicitDeletion() {
        render()
        click("domain_lists_btn")
        val toggle = compose.onNode(isToggleable() and hasAnyAncestor(hasTestTag("domain_list_card_default")))
        toggle.assertIsOff().performClick()
        toggle.assertIsOn()
        assertTrue(domains.load().single().isActive)
        click("domain_list_add_fab")
        compose.onNodeWithTag("add_list_name").performTextReplacement("Additional")
        compose.onNodeWithTag("add_list_sites").performTextReplacement(" two.example \n\n three.example ")
        click("add_list_confirm")
        val custom = domains.load().single { !it.isBuiltIn }
        assertEquals(listOf("two.example", "three.example"), custom.domains)
        text(R.string.domain_list_reset_defaults).performClick()
        toggle.assertIsOff()
        assertEquals(defaults + custom, domains.load())
        compose.onNodeWithTag("domain_list_delete_" + custom.id).performScrollTo().performClick()
        compose.onNodeWithText("Additional").assertDoesNotExist()
        assertEquals(defaults, domains.load())
    }

    @Test
    fun invalidDomainDraftRemainsOpenUntilCorrectionAndValidInputPersists() {
        render()
        click("domain_lists_btn")
        val file = folder.root.resolve("domain_lists.json")
        val before = file.readBytes()
        click("domain_list_add_fab")
        val invalidDraft = "two.example\nnot a host"
        compose.onNodeWithTag("add_list_name").performTextReplacement("Additional")
        compose.onNodeWithTag("add_list_sites").performTextReplacement(invalidDraft)
        click("add_list_confirm")
        text(R.string.domain_list_invalid_domain).assertIsDisplayed()
        compose.onNodeWithTag("add_list_name").assertTextContains("Additional")
        compose.onNodeWithTag("add_list_sites").assertTextContains(invalidDraft)
        assertNull(model.domainListFailure.value)
        assertEquals(defaults, model.domainLists.value)
        assertTrue(before.contentEquals(file.readBytes()))

        compose.onNodeWithTag("add_list_sites").performTextReplacement("two.example\nthree.example")
        click("add_list_confirm")
        compose.onNodeWithTag("add_list_name").assertDoesNotExist()
        compose.onNodeWithText("Additional").assertIsDisplayed()
        assertEquals(model.domainLists.value, domains.loadForBackup())
        assertEquals(listOf("two.example", "three.example"), domains.loadForBackup().single { !it.isBuiltIn }.domains)
    }

    @Test
    fun overflowRejectsOnlyNumericChangesAndCorrectionCommitsTheEntireDraft() {
        render()
        val initial = preferences.load()
        click("strategy_settings_btn")
        click("settings_use_custom_toggle")
        compose.onNodeWithTag("settings_custom_strategies").performTextReplacement(winner.command)
        compose.onNodeWithTag("settings_timeout").performTextReplacement("12")
        compose.onNodeWithTag("settings_delay").performTextReplacement("9223372036854775808")
        compose.onNodeWithTag("settings_save_btn").performScrollTo().performClick()
        text(R.string.strategy_settings_field_empty).assertExists()
        val custom = initial.copy(useCustomStrategies = true, customStrategies = winner.command)
        assertEquals(custom, preferences.load())
        compose.onNodeWithTag("settings_delay").performTextReplacement("1250")
        compose.onNodeWithTag("settings_save_btn").performScrollTo().performClick()
        text(R.string.strategy_settings_field_empty).assertDoesNotExist()
        assertEquals(custom.copy(timeoutSeconds = 12, delayBetweenMs = 1250), preferences.load())
        assertEquals(preferences.load(), model.settings.value)
    }
}
