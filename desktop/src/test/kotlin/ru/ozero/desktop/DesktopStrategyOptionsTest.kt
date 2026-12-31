package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.app.ui.strategy.EvolutionUiPhase
import ru.ozero.app.ui.strategy.EvolutionUiState
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiSiteResult
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCandidate
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.settings.DesktopStrings

@OptIn(ExperimentalTestApi::class)
internal class DesktopStrategyOptionsTest {
    @TempDir
    lateinit var dir: Path

    @ParameterizedTest
    @ValueSource(strings = ["ru", "ar"])
    fun `compact strategy route saves limits and applies a measured deep result`(language: String) = runComposeUiTest {
        val path = dir.resolve("strategy.json")
        val options = DesktopStrategyOptions(path)
        val result = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s1", "-s1"), listOf(DesktopByeDpiSiteResult("example.com", 5, 204)),
        )
        val progress = EvolutionUiState(
            phase = EvolutionUiPhase.Finished, topChromosomes = listOf("-s1" to 1.0), isInitializing = false,
        )
        val state = mutableStateOf(DesktopByeDpiStrategyState())
        var applied: DesktopByeDpiStrategyResult? = null
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                Box(Modifier.size(360.dp, 640.dp)) {
                    DesktopByeDpiStrategyScreen(
                        Modifier, state.value,
                        true, true, {}, {}, {}, { applied = it }, options = options,
                    )
                }
            }
        }
        onNodeWithTag("scan_mode_deep").assertIsSelected()
        onNodeWithTag("scan_mode_fast").performClick()
        onNodeWithTag("strategy_settings_btn").performClick()
        onNodeWithText(DesktopStrings.get("strategy_settings_title", language)).assertIsDisplayed()
        onNodeWithTag("settings_timeout").performScrollTo().performTextReplacement("14")
        onNodeWithTag("settings_save_btn").performScrollTo().performClick()
        runOnIdle {
            val restored = DesktopStrategyOptions(path).value
            assertEquals(14, restored.timeoutSeconds)
            assertEquals(false, restored.evolutionMode)
        }
        onNodeWithTag("strategy_settings_sheet").performSemanticsAction(SemanticsActions.Dismiss)
        runOnIdle { state.value = DesktopByeDpiStrategyState(results = listOf(result)) }
        onNodeWithTag("strategy_apply_0").performScrollTo().assertIsDisplayed()
        onNodeWithTag("scan_mode_deep").performClick()
        runOnIdle { state.value = state.value.copy(evolution = progress, cleanupPending = true) }
        onNodeWithTag("evolution_apply_0").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("evolution_save_0").assertIsNotEnabled()
        runOnIdle { state.value = state.value.copy(cleanupPending = false) }
        onNodeWithTag("evolution_apply_0").performScrollTo().performClick()
        runOnIdle { assertEquals(result, applied) }
    }
}

@androidx.compose.runtime.Composable
internal fun fastStrategyOptions() = androidx.compose.runtime.remember {
    DesktopStrategyOptions(null, ru.ozero.app.ui.strategy.StrategyTestSettings(evolutionMode = false))
}
