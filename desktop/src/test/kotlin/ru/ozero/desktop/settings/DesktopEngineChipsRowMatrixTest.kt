package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopEngineChipsRowMatrixTest {
    @Test
    fun `selected state is exclusive for auto every engine and unknown ids`() = runComposeUiTest {
        val order = listOf("FPTN", "UNKNOWN", "WARP", "FPTN")
        val engines = desktopManualEngineChipOrder(order)
        val candidates = listOf<String?>(null) + engines.map(DesktopEngineOption::name) + "UNKNOWN_SELECTED"
        var selected by mutableStateOf<String?>(null)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(1800.dp)) {
                    DesktopEngineChipsRow(selectedEngineId = selected, engineOrder = order, onSelect = {})
                }
            }
        }

        candidates.forEach { selectedId ->
            runOnIdle { selected = selectedId }
            waitForIdle()
            val selectedTags = (listOf("AUTO") + engines.map(DesktopEngineOption::name)).filter { id ->
                val tag = "$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$id"
                onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.Selected]
            }
            val expected = if (selectedId == "UNKNOWN_SELECTED") emptyList() else listOf(selectedId ?: "AUTO")
            assertEquals(expected, selectedTags)
        }
    }

    @Test
    fun `every visible chip remains actionable and returns only its stable engine id`() = runComposeUiTest {
        val engineOrder = listOf("SINGBOX", "WARP", "SINGBOX", "removed-engine")
        val expected = listOf<DesktopEngineOption?>(null) + desktopManualEngineChipOrder(engineOrder)
        val selected = mutableListOf<String?>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(1800.dp)) {
                    DesktopEngineChipsRow(
                        selectedEngineId = "WARP",
                        engineOrder = engineOrder,
                        onSelect = { selected += it },
                    )
                }
            }
        }

        expected.forEach { engine ->
            val id = engine?.name ?: "AUTO"
            val chip = onNodeWithTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$id")
            chip.performScrollTo()
            chip.assertIsEnabled()
            chip.assertIsDisplayed()
            chip.performClick()
            assertEquals(engine?.name, selected.last())
        }

        assertEquals(expected.map { it?.name }, selected)
        onAllNodesWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}UNKNOWN").assertCountEquals(0)
        assertEquals(DesktopEngineOption.entries.size + 1, expected.size)
        assertTrue(
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
                .fetchSemanticsNode().config[SemanticsProperties.Selected],
        )
    }
}
