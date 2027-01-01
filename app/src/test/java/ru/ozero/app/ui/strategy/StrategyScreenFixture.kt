package ru.ozero.app.ui.strategy

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Rule
import ru.ozero.app.ui.theme.OzeroTheme

abstract class StrategyScreenFixture {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    protected val running = MutableStateFlow(false)
    protected val results = MutableStateFlow<List<StrategyResult>>(emptyList())
    protected val domains = MutableStateFlow<List<DomainList>>(emptyList())
    protected val saved = MutableStateFlow<List<SavedStrategy>>(emptyList())
    protected val evolution = MutableStateFlow<EvolutionUiState?>(null)
    protected val summary = MutableStateFlow<StrategyRunSummary?>(null)
    protected val error = MutableStateFlow<StrategyTestError?>(null)
    protected val options = MutableStateFlow(StrategyTestSettings(evolutionMode = false))
    protected val history = MutableStateFlow<List<UsageEntry>>(emptyList())
    protected val network = MutableStateFlow("")
    protected val applySuccess = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    protected val model = mockk<StrategyTestViewModel>(relaxUnitFun = true)
    protected var backCount = 0

    protected fun bindModel(target: StrategyTestViewModel = model) {
        every { target.isRunning } returns running
        every { target.strategies } returns results
        every { target.domainLists } returns domains
        every { target.domainListFailure } returns MutableStateFlow<DomainListFailureReceipt?>(null)
        every { target.savedStrategies } returns saved
        every { target.evolutionState } returns evolution
        every { target.runSummary } returns summary
        every { target.errorMessage } returns error
        every { target.settings } returns options
        every { target.usageHistory } returns history
        every { target.currentNetworkId } returns network
        every { target.applySuccess } returns applySuccess
        every { target.onApply(any()) } answers {
            applySuccess.tryEmit(Unit)
            Unit
        }
        every { target.onSettingsChange(any()) } answers { options.value = firstArg() }
        every { target.onEdit(any<SavedStrategyEdit>(), any()) } answers { lastArg<(Boolean) -> Unit>()(true) }
        every { target.onAddManual(any(), any(), any()) } answers {
            lastArg<(SavedStrategyAddResult) -> Unit>()(SavedStrategyAddResult.SAVED)
        }
        every { target.onErrorDismiss() } answers { error.value = null }
        every { target.onStart() } answers { running.value = true }
        every { target.onStop() } answers { running.value = false }
    }

    protected fun render(): StateRestorationTester {
        bindModel()
        return StateRestorationTester(compose).also { tester ->
            tester.setContent {
                OzeroTheme {
                    StrategyTestScreen(onBack = { backCount++ }, viewModel = model)
                }
            }
            tag("strategy_test_screen").assertIsDisplayed()
        }
    }

    protected fun renderForRecreation() {
        bindModel()
        attachScreen()
    }

    protected fun recreateWithSheet() {
        compose.activityRule.scenario.recreate()
        attachScreen()
    }

    private fun attachScreen() {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                OzeroTheme {
                    StrategyTestScreen(onBack = { backCount++ }, viewModel = model)
                }
            }
        }
        compose.waitForIdle()
    }

    protected fun tag(value: String) = compose.onNodeWithTag(value)

    protected fun label(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    protected fun text(id: Int, vararg args: Any) = compose.onNodeWithText(label(id, *args))

    protected fun click(value: String) {
        tag(value).assertIsDisplayed().performClick()
        compose.waitForIdle()
    }

    protected fun update(block: () -> Unit) {
        compose.runOnIdle(block)
        compose.waitForIdle()
    }
}
