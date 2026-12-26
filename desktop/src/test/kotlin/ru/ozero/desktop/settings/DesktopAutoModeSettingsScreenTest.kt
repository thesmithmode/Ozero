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
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopAutoModeSettingsScreenTest {
    @Test
    fun `narrow manual settings offer missing URnetwork after WARP without implicit consent`() = runComposeUiTest {
        var saves = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(260.dp, 420.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf("WARP", "FPTN"),
                        manualEngineId = "WARP",
                        onMove = { _, _ -> error("Priority must stay unchanged") },
                        proxyChainEnabled = false,
                        onProxyChainEnabledChange = {},
                        onEnableUrNetworkAuto = { ++saves == 1 },
                    )
                }
            }
        }
        val add = onNodeWithText("Добавить URnetwork после WARP")
        add.performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        onNodeWithText("Условия URnetwork").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        runOnIdle { assertEquals(0, saves) }
        add.performClick()
        onNodeWithText("Принять").performClick()
        runOnIdle { assertEquals(1, saves) }
    }

    @Test
    fun `URnetwork fallback needs explicit consent and keeps failed saves retryable`() = runComposeUiTest {
        var attempts = 0
        setContent {
            OzeroDesktopTheme {
                DesktopAutoModeSettingsScreen(
                    priority = listOf("WARP", "URNETWORK"),
                    manualEngineId = "WARP",
                    onMove = { _, _ -> error("Priority must stay unchanged") },
                    proxyChainEnabled = false,
                    onProxyChainEnabledChange = {},
                    onEnableUrNetworkAuto = { ++attempts == 2 },
                )
            }
        }

        onNodeWithText("Условия URnetwork и выбор Авто").performClick()
        onNodeWithText("Отмена").performClick()
        runOnIdle { assertEquals(0, attempts) }
        onNodeWithText("Условия URnetwork и выбор Авто").performClick()
        onNodeWithText("Принять").performClick()
        onNodeWithText("Не удалось сохранить подтверждение условий.").assertIsDisplayed()
        onNodeWithText("Принять").performClick()
        onNodeWithText("Условия URnetwork").assertDoesNotExist()
        runOnIdle { assertEquals(2, attempts) }
    }

    @Test
    fun `accepted terms allow choosing Auto without a second consent dialog`() = runComposeUiTest {
        val accepted = mutableStateOf(false)
        var selections = 0
        setContent {
            OzeroDesktopTheme {
                DesktopAutoModeSettingsScreen(
                    priority = listOf("WARP", "URNETWORK"),
                    manualEngineId = "WARP",
                    onMove = { _, _ -> error("Priority must stay unchanged") },
                    proxyChainEnabled = false,
                    onProxyChainEnabledChange = {},
                    urNetworkTermsAccepted = accepted.value,
                    onEnableUrNetworkAuto = {
                        selections++
                        true
                    },
                )
            }
        }
        onNodeWithText("Условия URnetwork и выбор Авто").performClick()
        onNodeWithText("Условия URnetwork").assertIsDisplayed()
        runOnIdle { accepted.value = true }
        onNodeWithText("Условия URnetwork").assertDoesNotExist()
        runOnIdle { assertEquals(0, selections) }
        onNodeWithText("Выбрать Авто").performClick()
        onNodeWithText("Условия URnetwork").assertDoesNotExist()
        runOnIdle { assertEquals(1, selections) }
    }

    @Test
    fun `custom order with URnetwork first gives guidance without silently reordering`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                DesktopAutoModeSettingsScreen(
                    priority = listOf("URNETWORK", "WARP"),
                    manualEngineId = null,
                    onMove = { _, _ -> error("Priority must stay unchanged") },
                    proxyChainEnabled = false,
                    onProxyChainEnabledChange = {},
                    onEnableUrNetworkAuto = { error("Unexpected consent") },
                )
            }
        }
        onNodeWithText("переместите его выше URnetwork", substring = true).assertExists()
        onNodeWithText("Условия URnetwork и выбор Авто").assertDoesNotExist()
    }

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

        onNodeWithText("Порядок Auto-режима").assertDoesNotExist()
        onNodeWithText("Ozero пробует движки в этом порядке. Первый рабочий — активен.").assertIsDisplayed()
        onNodeWithText("Запуск при входе в систему").assertDoesNotExist()
        onNodeWithText("Цепочка ByeDPI → Sing-box").assertExists()
        onNodeWithText("По умолчанию ByeDPI работает отдельно.", substring = true).assertExists()
        onNode(isToggleable()).performClick()
        assertEquals(true, chainEnabled)
    }

    @Test
    fun `Auto groups both WARP transports while preserving the first persisted id`() = runComposeUiTest {
        val moves = mutableListOf<Pair<String, Int>>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf("MASQUE", "WARP", "SINGBOX"),
                        manualEngineId = null,
                        onMove = { id, delta -> moves += id to delta },
                        proxyChainEnabled = false,
                        onProxyChainEnabledChange = {},
                    )
                }
            }
        }
        onNodeWithText("1. WARP").assertIsDisplayed()
        onNodeWithText("2. Sing-box").assertIsDisplayed()
        onNodeWithText("3. Sing-box").assertDoesNotExist()
        onAllNodesWithContentDescription("Ниже")[0].performSemanticsAction(SemanticsActions.OnClick)
        runOnIdle { assertEquals(listOf("MASQUE" to 1), moves) }
    }

    @Test
    fun `both priority arrows move the visible WARP row without changing transport order`() = runComposeUiTest {
        val priority = mutableStateOf(listOf("FPTN", "MASQUE", "WARP"))
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = priority.value,
                        manualEngineId = null,
                        onMove = { id, delta -> priority.value = desktopMoveAutoChoice(priority.value, id, delta) },
                        proxyChainEnabled = false,
                        onProxyChainEnabledChange = {},
                    )
                }
            }
        }
        for (block in listOf(listOf("MASQUE", "WARP"), listOf("WARP", "MASQUE"))) {
            runOnIdle { priority.value = listOf("FPTN") + block }
            onAllNodesWithContentDescription("Выше")[1].performSemanticsAction(SemanticsActions.OnClick)
            runOnIdle { assertEquals(block + "FPTN", priority.value) }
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
                            "REMOVED_ENGINE", DesktopEngineOption.SINGBOX.name, DesktopEngineOption.FPTN.name,
                        ),
                        manualEngineId = null,
                        onMove = { id, delta -> moves += id to delta },
                        proxyChainEnabled = true,
                        onProxyChainEnabledChange = {},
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
        onNode(isToggleable()).assertIsOn()
    }
}
