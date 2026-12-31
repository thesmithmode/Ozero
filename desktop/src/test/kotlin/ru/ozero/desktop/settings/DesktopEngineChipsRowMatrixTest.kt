package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopEngineChipsRowMatrixTest {
    @Test
    fun `both priority arrows swap only immediate neighbours`() {
        for (block in listOf(listOf("WARP", "MASQUE"), listOf("MASQUE", "WARP"))) {
            val before = listOf("FPTN") + block
            val after = listOf(block.first(), "FPTN", block.last())
            assertEquals(after, desktopMoveAutoChoice(before, "FPTN", 1))
            assertEquals(after, desktopMoveAutoChoice(before, block.first(), -1))
            assertEquals(before, desktopMoveAutoChoice(after, "FPTN", -1))
            assertEquals(before, desktopMoveAutoChoice(after, block.first(), 1))
        }
        assertEquals(
            listOf("WARP", "FPTN", "OPERA", "MASQUE"),
            desktopMoveAutoChoice(listOf("FPTN", "WARP", "OPERA", "MASQUE"), "FPTN", 1),
        )
    }

    @Test
    fun `the single WARP chip preserves a saved MASQUE transport`() = runComposeUiTest {
        val chosen = mutableListOf<String?>()
        setContent {
            OzeroDesktopTheme {
                DesktopEngineChipsRow("MASQUE", listOf("MASQUE", "WARP"), { chosen.add(it) })
            }
        }
        val warp = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        assertTrue(warp.fetchSemanticsNode().config[SemanticsProperties.Selected])
        onAllNodesWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}MASQUE").assertCountEquals(0)
        warp.performClick()
        assertEquals(listOf<String?>("MASQUE"), chosen)
    }

    @Test
    fun `reordering reveals the same selected engine without scrolling the page`() = runComposeUiTest {
        val chips = ScrollState(0)
        val page = ScrollState(0)
        var order by mutableStateOf(listOf("WARP"))
        setContent {
            OzeroDesktopTheme {
                Column(Modifier.width(240.dp).height(180.dp).verticalScroll(page)) {
                    DesktopEngineChipsRow("WARP", order, {}, scrollState = chips)
                    Spacer(Modifier.height(600.dp))
                }
            }
        }

        val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
        val warp = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        waitForIdle()
        assertEquals(0, chips.value)
        runOnIdle {
            order = DesktopEngineOption.entries.map { it.name }.filterNot { it == "WARP" } + "WARP"
        }
        waitForIdle()
        val viewport = row.getUnclippedBoundsInRoot()
        val chip = warp.getUnclippedBoundsInRoot()
        assertTrue(chip.left >= viewport.left && chip.right <= viewport.right)
        assertTrue(warp.fetchSemanticsNode().config[SemanticsProperties.Selected])
        assertTrue(chips.value > 0)
        assertEquals(0, page.value)
    }

    @Test
    fun `unknown selection leaves scroll unchanged and returning to auto reveals the first chip`() =
        runComposeUiTest {
            val chips = ScrollState(0)
            val last = desktopManualEngineChipOrder(emptyList()).last().name
            var selected by mutableStateOf<String?>("unknown")
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.width(240.dp)) {
                        DesktopEngineChipsRow(selected, emptyList(), {}, scrollState = chips)
                    }
                }
            }

            waitForIdle()
            assertEquals(0, chips.value)
            runOnIdle { selected = last }
            waitForIdle()
            assertTrue(chips.value > 0)
            val previous = chips.value
            runOnIdle { selected = "unknown" }
            waitForIdle()
            assertEquals(previous, chips.value)
            runOnIdle { selected = null }
            waitForIdle()
            assertEquals(0, chips.value)
        }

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
    fun `keyboard can focus and select a chip with the shared scrollbar`() = runComposeUiTest {
        val chosen = mutableListOf<String?>()
        setContent {
            OzeroDesktopTheme {
                DesktopEngineChipsRow(null, listOf("WARP"), { chosen.add(it) }, showScrollbar = false)
            }
        }
        val warp = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        warp.performSemanticsAction(SemanticsActions.RequestFocus)
        warp.performKeyInput {
            keyDown(Key.Enter)
            keyUp(Key.Enter)
        }
        assertEquals(listOf<String?>("WARP"), chosen)
    }

    @Test
    fun `keyboard scrolls the narrow engine strip without selecting an engine or moving the page`() =
        checkKeyboardScroll(languageTag = "ru", forward = Key.DirectionRight, backward = Key.DirectionLeft)

    @Test
    fun `keyboard scrolls the Arabic engine strip from right to left without moving the page`() =
        checkKeyboardScroll(languageTag = "ar", forward = Key.DirectionLeft, backward = Key.DirectionRight)

    private fun checkKeyboardScroll(languageTag: String, forward: Key, backward: Key) =
        runComposeUiTest {
            val chips = ScrollState(0)
            val page = ScrollState(0)
            setContent {
                OzeroDesktopTheme(languageTag = languageTag) {
                    Column(Modifier.width(220.dp).height(160.dp).verticalScroll(page)) {
                        DesktopEngineChipsRow(null, emptyList(), { error("Unexpected selection") }, scrollState = chips)
                        Spacer(Modifier.height(600.dp))
                    }
                }
            }
            val bar = onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG)
            bar.performSemanticsAction(SemanticsActions.RequestFocus)
            bar.assertIsFocused()
            bar.performKeyInput { pressKey(forward) }
            waitForIdle()
            assertTrue(chips.value in 1 until chips.maxValue)
            bar.performKeyInput { pressKey(Key.MoveEnd) }
            waitForIdle()
            assertEquals(chips.maxValue, chips.value)
            bar.performKeyInput { pressKey(backward) }
            waitForIdle()
            assertTrue(chips.value in 1 until chips.maxValue)
            bar.performKeyInput { pressKey(Key.MoveHome) }
            waitForIdle()
            assertEquals(0, chips.value)
            assertEquals(0, page.value)
            bar.assertIsFocused()
        }

    @Test
    fun `wheel scrolls chips first and reaches the page at the row boundary`() = runComposeUiTest {
        val chips = ScrollState(0)
        val page = ScrollState(0)
        setContent {
            OzeroDesktopTheme {
                Column(Modifier.width(220.dp).height(160.dp).verticalScroll(page)) {
                    DesktopEngineChipsRow(null, emptyList(), {}, scrollState = chips)
                    Spacer(Modifier.height(600.dp))
                }
            }
        }
        onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).assertExists()
        val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
        row.performMouseInput {
            moveTo(center)
            scroll(1f)
        }
        waitForIdle()
        assertTrue(chips.value in 1 until chips.maxValue)
        assertEquals(0, page.value)
        row.performMouseInput { scroll(100f) }
        waitForIdle()
        assertEquals(chips.maxValue, chips.value)
        assertEquals(0, page.value)
        row.performMouseInput { scroll(1f) }
        waitForIdle()
        assertTrue(page.value > 0)
    }

    @Test
    fun `selected engine is revealed on entry and change without moving the page or overriding manual scroll`() =
        runComposeUiTest {
            val chips = ScrollState(0)
            val page = ScrollState(0)
            var selected by mutableStateOf<String?>("OPERA")
            var refreshed by mutableStateOf(false)
            setContent {
                OzeroDesktopTheme {
                    Column(Modifier.width(340.dp).height(240.dp).verticalScroll(page)) {
                        Spacer(Modifier.height(24.dp))
                        DesktopEngineChipsRow(
                            selectedEngineId = selected,
                            engineOrder = listOf("WARP", "SINGBOX", "FPTN", "OPERA"),
                            onSelect = { selected = it },
                            scrollState = chips,
                        )
                        Spacer(Modifier.height(if (refreshed) 620.dp else 600.dp))
                    }
                }
            }

            val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
            fun assertRevealed() {
                val viewport = row.getUnclippedBoundsInRoot()
                val chip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA").getUnclippedBoundsInRoot()
                assertTrue(chip.left >= viewport.left && chip.right <= viewport.right)
                assertEquals(0, page.value)
                assertTrue(chips.value > 0)
            }

            assertRevealed()
            row.performMouseInput {
                moveTo(center)
                scroll(-100f)
            }
            waitForIdle()
            assertEquals(0, chips.value)
            assertEquals(0, page.value)
            val opera = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA")
            assertTrue(opera.fetchSemanticsNode().config[SemanticsProperties.Selected])
            assertTrue(opera.getUnclippedBoundsInRoot().right > row.getUnclippedBoundsInRoot().right)
            runOnIdle { refreshed = true }
            waitForIdle()
            assertEquals(0, chips.value)
            assertEquals(0, page.value)
            runOnIdle { selected = "FPTN" }
            waitForIdle()
            val viewport = row.getUnclippedBoundsInRoot()
            val fptn = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}FPTN").getUnclippedBoundsInRoot()
            assertTrue(fptn.left >= viewport.left && fptn.right <= viewport.right)
            assertEquals(0, page.value)
            runOnIdle { selected = "OPERA" }
            waitForIdle()
            assertRevealed()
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
        assertEquals(
            listOf(null, "SINGBOX", "WARP", "BYEDPI", "URNETWORK", "FPTN", "OPERA", "GFVPN"),
            expected.map { it?.name },
        )
        onAllNodesWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP").assertCountEquals(1)
        onAllNodesWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}MASQUE").assertCountEquals(0)
        onAllNodesWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}TGWSS").assertCountEquals(0)
        onAllNodesWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}MASQUE").assertCountEquals(0)
        assertTrue(
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
                .fetchSemanticsNode().config[SemanticsProperties.Selected],
        )
    }
}
