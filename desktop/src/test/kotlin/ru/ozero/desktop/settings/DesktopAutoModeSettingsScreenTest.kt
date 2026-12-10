package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
                        proxyChainEnabled = false,
                        onProxyChainEnabledChange = {},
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
    fun `auto mode keeps chain opt-in without duplicate auto-start control`() = runComposeUiTest {
        var chainEnabled: Boolean? = null
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 600.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.BYEDPI.name),
                        manualEngineId = null,
                        onMove = { _, _ -> },
                        proxyChainEnabled = false,
                        onProxyChainEnabledChange = { chainEnabled = it },
                    )
                }
            }
        }

        onNodeWithText("Запуск при входе в систему").assertDoesNotExist()
        onNodeWithText("Цепочка ByeDPI → Sing-box").assertExists()
        onNodeWithText("По умолчанию ByeDPI работает отдельно.", substring = true).assertExists()
        onNode(isToggleable()).performClick()
        assertEquals(true, chainEnabled)
    }

    @Test
    fun `unknown priority ids are omitted while valid row callbacks keep their ids`() = runComposeUiTest {
        val moves = mutableListOf<Pair<String, Int>>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf("REMOVED_ENGINE", DesktopEngineOption.SINGBOX.name),
                        manualEngineId = null,
                        onMove = { id, delta -> moves += id to delta },
                        proxyChainEnabled = true,
                        onProxyChainEnabledChange = {},
                    )
                }
            }
        }

        onNodeWithText("1. Sing-box").assertDoesNotExist()
        onNodeWithText("2. Sing-box").assertIsDisplayed()
        onAllNodesWithContentDescription("Выше")[0]
            .assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        runOnIdle { assertEquals(listOf(DesktopEngineOption.SINGBOX.name to -1), moves) }
        onNode(isToggleable()).assertIsOn()
    }
}
