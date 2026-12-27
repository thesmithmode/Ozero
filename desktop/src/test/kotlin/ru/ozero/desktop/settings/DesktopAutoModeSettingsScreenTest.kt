package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopAutoModeSettingsScreenTest {
    @Test
    fun `manual mode shows guidance and priority actions respect order boundaries`() = runComposeUiTest {
        val moves = mutableListOf<Pair<String, Int>>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.BYEDPI.name),
                        manualEngineId = DesktopEngineOption.WARP.name,
                        onMove = { id, delta -> moves += id to delta },
                    )
                }
            }
        }

        onNodeWithText(
            "Сейчас выбран движок вручную. Auto-режим неактивен — изменения сохранятся, " +
                "но применятся при возврате в Авто.",
        ).assertIsDisplayed()
        onNodeWithText("1. Sing-box").assertIsDisplayed()
        onNodeWithText("2. ByeDPI").assertIsDisplayed()

        val moveUp = onAllNodesWithContentDescription("Выше")
        val moveDown = onAllNodesWithContentDescription("Ниже")
        moveUp.assertCountEquals(2)
        moveDown.assertCountEquals(2)
        moveUp[0].assertIsNotEnabled()
        moveUp[1].assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        moveDown[0].assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        moveDown[1].assertIsNotEnabled()

        runOnIdle {
            assertEquals(listOf("BYEDPI" to -1, "SINGBOX" to 1), moves)
        }
    }

    @Test
    fun `Auto only shows priority controls`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 600.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.BYEDPI.name),
                        manualEngineId = null,
                        onMove = { _, _ -> },
                    )
                }
            }
        }

        onNodeWithText("Порядок Auto-режима").assertDoesNotExist()
        onNodeWithText("Ozero пробует движки в этом порядке. Первый рабочий — активен.").assertIsDisplayed()
        onNodeWithText("Запуск при входе в систему").assertDoesNotExist()
        onNodeWithText("Цепочка ByeDPI → Sing-box").assertDoesNotExist()
        onNodeWithText("Sing-box → ByeDPI").assertDoesNotExist()
        onNodeWithText("По умолчанию ByeDPI работает отдельно.", substring = true).assertDoesNotExist()
        onNode(isToggleable()).assertDoesNotExist()
    }

    @Test
    fun `Auto preserves each saved transport and sends its own id`() = runComposeUiTest {
        val moves = mutableListOf<Pair<String, Int>>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf("MASQUE", "WARP", "SINGBOX"),
                        manualEngineId = null,
                        onMove = { id, delta -> moves += id to delta },
                    )
                }
            }
        }
        onNodeWithText("1. WARP (MASQUE)").assertIsDisplayed()
        onNodeWithText("2. WARP").assertIsDisplayed()
        onNodeWithText("3. Sing-box").assertIsDisplayed()
        onAllNodesWithContentDescription("Ниже")[0].performSemanticsAction(SemanticsActions.OnClick)
        onAllNodesWithContentDescription("Выше")[1].performSemanticsAction(SemanticsActions.OnClick)
        runOnIdle { assertEquals(listOf("MASQUE" to 1, "WARP" to -1), moves) }
    }

    @Test
    fun `both priority arrows move only the selected transport`() = runComposeUiTest {
        val priority = mutableStateOf(listOf("FPTN", "MASQUE", "WARP"))
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = priority.value,
                        manualEngineId = null,
                        onMove = { id, delta -> priority.value = desktopMoveAutoChoice(priority.value, id, delta) },
                    )
                }
            }
        }
        for (block in listOf(listOf("MASQUE", "WARP"), listOf("WARP", "MASQUE"))) {
            runOnIdle { priority.value = listOf("FPTN") + block }
            onAllNodesWithContentDescription("Выше")[1].performSemanticsAction(SemanticsActions.OnClick)
            runOnIdle { assertEquals(listOf(block.first(), "FPTN", block.last()), priority.value) }
            onAllNodesWithContentDescription("Ниже")[0].performSemanticsAction(SemanticsActions.OnClick)
            runOnIdle { assertEquals(listOf("FPTN") + block, priority.value) }
        }
    }

    @Test
    fun `unknown priority ids are omitted while valid row callbacks keep their ids`() = runComposeUiTest {
        val moves = mutableListOf<Pair<String, Int>>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf(
                            "REMOVED_ENGINE", "TGWSS", "SINGBOX", "FPTN",
                        ),
                        manualEngineId = null,
                        onMove = { id, delta -> moves += id to delta },
                    )
                }
            }
        }

        onNodeWithText("1. Sing-box").assertIsDisplayed()
        onNodeWithText("2. FPTN").assertIsDisplayed()
        onNodeWithText("3. FPTN").assertDoesNotExist()
        onAllNodesWithContentDescription("Выше")[0].assertIsNotEnabled()
        onAllNodesWithContentDescription("Ниже")[1].assertIsNotEnabled()
        onAllNodesWithContentDescription("Ниже")[0]
            .assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        onAllNodesWithContentDescription("Выше")[1]
            .assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        runOnIdle {
            assertEquals(listOf(DesktopEngineOption.SINGBOX.name to 1, DesktopEngineOption.FPTN.name to -1), moves)
        }
        onNode(isToggleable()).assertDoesNotExist()
    }
}
