package ru.ozero.app.ui.strategy

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp

internal class SharedStrategyResultRetryChecks(
    private val ui: SemanticsNodeInteractionsProvider,
    private val render: (@Composable () -> Unit) -> Unit,
) {
    fun resultRetry(labels: StrategyScaffoldLabels, runOnIdle: (() -> Unit) -> Unit) {
        val command = "example"
        val failed = mutableStateOf(StrategyResult(command, isCompleted = true, lastError = "Start failed"))
        val presentation = mutableStateOf(StrategyResultPresentation(false, false, false, null))
        val events = mutableListOf<String>()
        render {
            Box(Modifier.size(330.dp, 560.dp)) {
                SharedStrategyTestScaffold(
                    isRunning = false,
                    strategies = listOf(failed.value),
                    savedStrategies = emptyList(),
                    evolutionState = null,
                    runSummary = "",
                    settings = null,
                    labels = labels,
                    onBack = { events += "back" },
                    onShowSheet = {},
                    onModeChange = null,
                    onRunToggle = { events += "retry" },
                    onApply = { events += "apply:$it" },
                    onToggleSave = { events += "save:$it" },
                    resultPresentation = mapOf(command to presentation.value),
                )
            }
        }
        val results = ui.onNodeWithTag("strategy_results")
        results.performScrollToNode(hasTestTag("strategy_item_0"))
        ui.onNodeWithText("Start failed").assertIsDisplayed()
        ui.onNodeWithText("—").assertIsDisplayed()
        ui.onNodeWithText("0/0", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("strategy_apply_0").assertDoesNotExist()
        ui.onNodeWithTag("strategy_save_0").assertDoesNotExist()

        results.performScrollToNode(hasTestTag("strategy_test_start_btn"))
        ui.onNodeWithTag("strategy_test_start_btn").performClick()
        runOnIdle {
            check(events == listOf("retry"))
            failed.value = StrategyResult(
                command,
                successCount = 1,
                totalRequests = 2,
                currentProgress = 2,
                isCompleted = true,
                avgDurationMs = 37L,
                lastSite = "site.example",
            )
            presentation.value = StrategyResultPresentation(true, true, true, null)
        }
        results.performScrollToNode(hasTestTag("strategy_item_0"))
        ui.onNodeWithText("Start failed").assertDoesNotExist()
        ui.onNodeWithText("2/2 · avg 37 ms · site.example").assertIsDisplayed()
        ui.onNodeWithText("1/2 · 50%").assertIsDisplayed()
        ui.onNodeWithTag("strategy_apply_0").performClick()
        ui.onNodeWithTag("strategy_save_0").performClick()
        runOnIdle {
            check(events == listOf("retry", "apply:$command", "save:$command"))
        }
    }
}
