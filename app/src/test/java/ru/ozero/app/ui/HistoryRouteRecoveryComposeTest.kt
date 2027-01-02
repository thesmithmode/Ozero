package ru.ozero.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.ui.logs.LogsScreenTestTags
import ru.ozero.app.ui.logs.LogsUiState
import ru.ozero.app.ui.logs.LogsViewModel
import ru.ozero.app.ui.logs.copyToClipboard
import ru.ozero.app.ui.stats.TrafficStatsTestTags
import ru.ozero.app.ui.stats.TrafficStatsViewModel
import ru.ozero.app.ui.stats.TrafficTimeframe
import ru.ozero.app.ui.strategy.DomainListFailureReceipt
import ru.ozero.app.ui.strategy.EvolutionUiPhase
import ru.ozero.app.ui.strategy.EvolutionUiState
import ru.ozero.app.ui.strategy.SavedStrategy
import ru.ozero.app.ui.strategy.SavedStrategyEdit
import ru.ozero.app.ui.strategy.StrategyTestError
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.app.ui.strategy.StrategyTestViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corestorage.dao.SessionStatsDao
import ru.ozero.corestorage.entity.SessionStatsEntity
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HistoryRouteRecoveryComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
    private val visible = mutableStateOf(true)
    private var backs = 0

    @After
    fun release() {
        rule.runOnUiThread { owner.viewModelStore.clear() }
    }

    private inline fun <reified V : ViewModel> render(screen: TopScreen, model: V): StateRestorationTester {
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(model))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[V::class.java] }
        val destination = RootNavigationDestination(
            screen = screen,
            onBack = {
                backs++
                visible.value = false
            },
            onConnectClick = { error("Unexpected connect") },
            onOpenEngineParams = { error("Unexpected engine") },
            destinations = emptyMap(),
        )
        val main = mockk<MainViewModel>()
        return StateRestorationTester(rule).also { tester ->
            tester.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                    OzeroTheme { if (visible.value) RootNavigationScreens(destination, main) }
                }
            }
            rule.waitForIdle()
        }
    }

    private fun reopen() {
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertEquals(false, visible.value)
        rule.runOnIdle { visible.value = true }
        rule.waitForIdle()
    }

    private fun tag(value: String) = rule.onNodeWithTag(value)
    private fun label(id: Int) = rule.activity.getString(id)

    @Test
    fun delayedExportSkipsMissingFileAndReopensWithoutStalePopup() {
        val model = mockk<LogsViewModel>(relaxed = true)
        val sample = LogEntry(1000L, LogLevel.ERROR, "UI", pid = 42, message = "sample")
        val state = MutableStateFlow(LogsUiState(entries = listOf(sample)))
        every { model.uiState } returns state
        val callbacks = mutableListOf<(File?) -> Unit>()
        every { model.createFilteredFile(LogLevel.ERROR, any(), any()) } answers {
            callbacks += thirdArg<(File?) -> Unit>()
        }
        val restoration = render(TopScreen.Logs, model)
        val share = tag(LogsScreenTestTags.SHARE_MENU)
        share.performClick()
        rule.onNode(isPopup()).assertExists()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNode(isPopup()).assertDoesNotExist()
        assertEquals(0, callbacks.size)
        val missing = File.createTempFile("removed", ".log", rule.activity.cacheDir)
        check(missing.delete())
        listOf(null, missing).forEachIndexed { index, result ->
            share.performClick()
            rule.onNode(hasText("ERROR") and hasAnyAncestor(isPopup())).performClick()
            rule.onNode(isPopup()).assertDoesNotExist()
            rule.runOnIdle { callbacks[index](result) }
            assertNull(shadowOf(rule.activity.application).nextStartedActivity)
            reopen()
            rule.onNode(isPopup()).assertDoesNotExist()
            rule.onNodeWithText("sample", substring = true).assertExists()
        }
        assertEquals(2, backs)
        verify(exactly = 2) { model.createFilteredFile(LogLevel.ERROR, any(), any()) }
    }

    @Test
    fun clipboardExpirationRespectsManualClearingAndReplacementWithSameLabel() {
        val manager = checkNotNull(rule.activity.getSystemService(ClipboardManager::class.java))
        fun export() = rule.runOnUiThread { copyToClipboard(rule.activity, "session", "original") }
        fun expire() = rule.runOnUiThread { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61)) }
        export()
        manager.clearPrimaryClip()
        expire()
        assertNull(manager.primaryClip)
        export()
        manager.setPrimaryClip(ClipData.newPlainText("session", "replacement"))
        expire()
        assertEquals("replacement", manager.primaryClip?.getItemAt(0)?.text)
        export()
        val multiple = ClipData.newPlainText("session", "original").apply { addItem(ClipData.Item("second")) }
        manager.setPrimaryClip(multiple)
        expire()
        assertEquals(2, manager.primaryClip?.itemCount)
        assertEquals("second", manager.primaryClip?.getItemAt(1)?.text)
        manager.clearPrimaryClip()
    }

    @Test
    fun activeLogFiltersFollowLatestMatchingEntryAcrossBackAndNewEvents() {
        val model = mockk<LogsViewModel>(relaxed = true)
        val events = (1..48).map { index ->
            val level = if (index % 2 == 0) LogLevel.ERROR else LogLevel.INFO
            LogEntry(1000L, level, "Monitor", pid = 42, message = "event#$index.")
        }
        val excluded = LogEntry(1000L, LogLevel.ERROR, "Other", pid = 42, message = "excluded")
        val state = MutableStateFlow(LogsUiState(entries = events + excluded))
        every { model.uiState } returns state
        every { model.onTagFilter(any()) } answers { state.value = state.value.copy(tagFilter = firstArg()) }
        every { model.onLevelFilter(any()) } answers { state.value = state.value.copy(levelFilter = firstArg()) }
        render(TopScreen.Logs, model)
        tag(LogsScreenTestTags.filterChip("Monitor")).performClick()
        tag(LogsScreenTestTags.filterChip("ERROR")).performClick()
        rule.onNodeWithText("event#48.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("event#47.", substring = true).assertDoesNotExist()
        rule.onNodeWithText("excluded", substring = true).assertDoesNotExist()
        reopen()
        assertEquals(24, state.value.filteredEntries.size)
        state.value = state.value.copy(entries = events.filter { it.level == LogLevel.INFO })
        rule.onNodeWithText(label(R.string.logs_empty)).assertIsDisplayed()
        val latest = LogEntry(1001L, LogLevel.ERROR, "Monitor", pid = 42, message = "recovered")
        state.value = state.value.copy(entries = events + latest)
        rule.onNodeWithText("recovered", substring = true).assertIsDisplayed()
        rule.onNodeWithText(label(R.string.logs_empty)).assertDoesNotExist()
    }

    private fun session(id: Long, engine: String, start: Long, bytes: Long) = SessionStatsEntity(
        id = id,
        engineId = engine,
        startedAt = start,
        endedAt = start + 1000L,
        durationMs = 1000L,
        rxBytes = bytes,
        txBytes = bytes / 2,
        finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
    )

    @Test
    fun historyRetainsSelectedPeriodAndFilterButNeverReopensClearConfirmation() {
        val now = System.currentTimeMillis() - 10_000L
        val first = session(1, "WARP", now, 4000L)
        val second = session(2, "FPTN", now - 60_000L, 8000L)
        val stream = MutableStateFlow(listOf(first, second))
        val dao = mockk<SessionStatsDao>(relaxed = true)
        every { dao.observeFrom(any()) } returns stream
        every { dao.observeAll() } returns stream
        val model = rule.runOnUiThread { TrafficStatsViewModel(dao) }
        val restoration = render(TopScreen.StatsHistory, model)
        tag("tf_all").performScrollTo().performClick()
        tag("engine_filter_WARP").performClick()
        rule.onNodeWithText(label(R.string.stats_traffic_sessions) + " (1)").performScrollTo().performClick()
        tag("clear_sessions").performClick()
        val confirmation = rule.onNodeWithText(label(R.string.stats_history_clear_title))
        confirmation.assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        confirmation.assertDoesNotExist()
        reopen()
        tag("delete_session_1").assertExists()
        tag("delete_session_2").assertDoesNotExist()
        assertEquals(TrafficTimeframe.ALL, model.timeframe.value)
        assertEquals(setOf("WARP"), model.engineFilter.value)
        assertEquals(4000L, model.summary.value.totalRx)
        stream.value = listOf(second)
        tag(TrafficStatsTestTags.CHART).assertDoesNotExist()
        tag("clear_sessions").assertDoesNotExist()
        stream.value = listOf(second, first.copy(id = 3, rxBytes = 5000L))
        tag(TrafficStatsTestTags.CHART).assertIsDisplayed()
        tag("delete_session_3").assertExists()
        assertEquals(5000L, model.summary.value.totalRx)
        coVerify(exactly = 0) { dao.deleteCompleted() }
    }

    @Test
    fun deepScanRestoresRunningProgressThenStopsBeforeLeavingAndDiscardsEditDraft() {
        val model = mockk<StrategyTestViewModel>(relaxUnitFun = true)
        val running = MutableStateFlow(true)
        val progress = MutableStateFlow<EvolutionUiState?>(
            EvolutionUiState(
                phase = EvolutionUiPhase.InitialPopulation,
                isInitializing = true,
                evaluatingCommand = "active candidate",
                evaluatingIndex = 2,
                evaluatingTotal = 5,
            ),
        )
        val error = MutableStateFlow<StrategyTestError?>(null)
        every { model.isRunning } returns running
        every { model.strategies } returns MutableStateFlow(emptyList())
        every { model.domainLists } returns MutableStateFlow(emptyList())
        every { model.domainListFailure } returns MutableStateFlow<DomainListFailureReceipt?>(null)
        every { model.savedStrategies } returns MutableStateFlow(listOf(SavedStrategy("a", "sample", "saved")))
        every { model.evolutionState } returns progress
        every { model.runSummary } returns MutableStateFlow(
            ru.ozero.app.ui.strategy.StrategyRunSummary.Testing(1, 1, "phase one"),
        )
        every { model.errorMessage } returns error
        every { model.settings } returns MutableStateFlow(StrategyTestSettings(evolutionMode = true))
        every { model.usageHistory } returns MutableStateFlow(emptyList())
        every { model.currentNetworkId } returns MutableStateFlow("")
        every { model.applySuccess } returns MutableSharedFlow()
        every { model.onStop() } answers { running.value = false }
        every { model.onErrorDismiss() } answers { error.value = null }
        val restoration = render(TopScreen.StrategyTest, model)
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("active candidate").assertIsDisplayed()
        val indicators = rule.onAllNodes(hasAnyAncestor(hasTestTag("evolution_state_card"))).fetchSemanticsNodes()
            .filter { SemanticsProperties.ProgressBarRangeInfo in it.config }
        assertEquals(0.4f, indicators.single().config[SemanticsProperties.ProgressBarRangeInfo].current)
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        tag("strategy_test_start_btn").assertExists()
        verify(exactly = 1) { model.onStop() }
        assertEquals(0, backs)
        error.value = StrategyTestError.NoSites
        tag("strategy_test_error_dialog").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(label(R.string.strategy_test_error_close)).performClick()
        tag("strategy_test_error_dialog").assertDoesNotExist()
        reopen()
        tag("saved_strategies_btn").performClick()
        tag("saved_edit_a").performClick()
        rule.onAllNodes(hasSetTextAction())[0].performTextReplacement("discarded")
        rule.onNodeWithText(label(R.string.saved_strategy_cancel)).performClick()
        tag("saved_edit_a").performClick()
        rule.onAllNodes(hasSetTextAction())[0].assertTextContains("saved")
        verify(exactly = 0) { model.onEdit(any<SavedStrategyEdit>(), any()) }
        verify(exactly = 0) { model.onStart() }
    }
}
