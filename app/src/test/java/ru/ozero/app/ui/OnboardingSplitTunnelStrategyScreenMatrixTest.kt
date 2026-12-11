package ru.ozero.app.ui

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.onboarding.OnboardingScreen
import ru.ozero.app.ui.onboarding.OnboardingState
import ru.ozero.app.ui.onboarding.OnboardingViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.splittunnel.AppRow
import ru.ozero.app.ui.splittunnel.SplitTunnelScreen
import ru.ozero.app.ui.splittunnel.SplitTunnelTestTags
import ru.ozero.app.ui.splittunnel.SplitTunnelUiState
import ru.ozero.app.ui.splittunnel.SplitTunnelViewModel
import ru.ozero.app.ui.strategy.EvolutionUiState
import ru.ozero.app.ui.strategy.StrategyTestScreen
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.app.ui.strategy.StrategyTestViewModel
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.SplitTunnelMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnboardingSplitTunnelStrategyScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun onboardingScreenRoutesLocaleModeNavigationAndCompletion() {
        val state = MutableStateFlow(OnboardingState())
        val locale = MutableStateFlow<String?>(null)
        val appMode = MutableStateFlow(AppMode.SIMPLE)
        val viewModel = mockk<OnboardingViewModel>(relaxed = true)
        every { viewModel.state } returns state
        every { viewModel.currentLocale } returns locale
        every { viewModel.currentAppMode } returns appMode
        var completions = 0

        composeRule.setContent {
            OzeroTheme {
                OnboardingScreen(onCompleted = { completions++ }, viewModel = viewModel)
            }
        }

        composeRule.onNodeWithTag("onboarding").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_locale_ru").performClick()
        verify(exactly = 1) { viewModel.onLocaleSelect("ru") }
        composeRule.onNodeWithTag("onboarding_next").performClick()
        verify(exactly = 1) { viewModel.onNext() }

        composeRule.runOnIdle {
            state.value = OnboardingState(pageIndex = OnboardingViewModel.TOTAL_PAGES - 1)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("onboarding_mode_expert").performScrollTo().performClick()
        verify(exactly = 1) { viewModel.onAppModeSelect(AppMode.EXPERT) }
        composeRule.onNodeWithTag("onboarding_finish").performClick()
        verify(exactly = 1) { viewModel.onFinish() }

        composeRule.runOnIdle {
            state.value = state.value.copy(completed = true)
        }
        composeRule.waitForIdle()
        assertEquals(1, completions)
    }

    @Test
    fun splitTunnelScreenStateAndInteractionMatrixForwardsSafeControls() {
        val state = MutableStateFlow<SplitTunnelUiState>(SplitTunnelUiState.Loading)
        val viewModel = mockk<SplitTunnelViewModel>(relaxed = true)
        every { viewModel.uiState } returns state
        coEvery { viewModel.loadIcon(any()) } returns null

        composeRule.setContent {
            OzeroTheme {
                SplitTunnelScreen(onBack = {}, viewModel = viewModel)
            }
        }

        composeRule.onNodeWithTag(SplitTunnelTestTags.LOADING).assertIsDisplayed()
        verify(atLeast = 1) { viewModel.onResume() }
        verify(exactly = 1) { viewModel.onQuery("") }

        val app = AppRow(
            packageName = "org.example.browser",
            label = "Example Browser",
            isSystem = true,
            included = false,
        )
        composeRule.runOnIdle {
            state.value = SplitTunnelUiState.Content(
                mode = SplitTunnelMode.ALLOWLIST,
                query = "",
                apps = listOf(app),
                selectedCount = 1,
                editable = true,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertIsDisplayed()
        composeRule.onNodeWithTag(SplitTunnelTestTags.APP_ROW_PREFIX + app.packageName).assertIsDisplayed()
        composeRule.onNodeWithTag(SplitTunnelTestTags.MODE_SEGMENT_PREFIX + SplitTunnelMode.BLOCKLIST.name)
            .performClick()
        composeRule.onNodeWithTag(SplitTunnelTestTags.SEARCH).performTextInput("browser")
        composeRule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).performClick()
        verify(exactly = 1) { viewModel.onModeChange(SplitTunnelMode.BLOCKLIST) }
        verify(exactly = 1) { viewModel.onQuery("browser") }
        verify(exactly = 1) { viewModel.onClearAll() }

        composeRule.runOnIdle {
            state.value = SplitTunnelUiState.Content(
                mode = SplitTunnelMode.ALLOWLIST,
                query = "",
                apps = listOf(app),
                selectedCount = 0,
                editable = false,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SplitTunnelTestTags.DISABLED_BANNER).assertIsDisplayed()
        composeRule.onNodeWithTag(SplitTunnelTestTags.SEARCH).assertIsNotEnabled()
        composeRule.onNodeWithTag(
            SplitTunnelTestTags.MODE_SEGMENT_PREFIX + SplitTunnelMode.BLOCKLIST.name,
        ).assertIsNotEnabled()

        composeRule.runOnIdle {
            state.value = SplitTunnelUiState.Content(
                mode = SplitTunnelMode.ALL,
                query = "",
                apps = emptyList(),
                selectedCount = 0,
                editable = true,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SplitTunnelTestTags.MODE_DESCRIPTION).assertIsDisplayed()
        composeRule.onAllNodesWithTag(SplitTunnelTestTags.SEARCH).assertCountEquals(0)
    }

    @Test
    fun strategyTestScreenRendersOfflineControlsWithoutStartingScan() {
        val viewModel = mockk<StrategyTestViewModel>(relaxed = true)
        every { viewModel.isRunning } returns MutableStateFlow(false)
        every { viewModel.strategies } returns MutableStateFlow(emptyList())
        every { viewModel.domainLists } returns MutableStateFlow(emptyList())
        every { viewModel.savedStrategies } returns MutableStateFlow(emptyList())
        every { viewModel.evolutionState } returns MutableStateFlow<EvolutionUiState?>(null)
        every { viewModel.runSummary } returns MutableStateFlow("")
        every { viewModel.errorMessage } returns MutableStateFlow(null)
        every { viewModel.settings } returns MutableStateFlow(StrategyTestSettings(evolutionMode = false))
        every { viewModel.usageHistory } returns MutableStateFlow(emptyList())
        every { viewModel.currentNetworkId } returns MutableStateFlow("")

        composeRule.setContent {
            OzeroTheme {
                StrategyTestScreen(onBack = {}, viewModel = viewModel)
            }
        }

        composeRule.onNodeWithTag("strategy_test_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("strategy_test_start_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_mode_deep").performClick()
        verify(exactly = 1) { viewModel.onSettingsChange(match { it.evolutionMode }) }
        verify(exactly = 0) { viewModel.onStart() }
    }
}
