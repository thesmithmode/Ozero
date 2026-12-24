package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow

@OptIn(ExperimentalTestApi::class)
class UrnetworkDesktopSettingsScreenTest {
    @Test
    fun `unsupported failed runtime shows safe status and keeps terms dialog open after save failure`() =
        runComposeUiTest {
            var acceptanceAttempts = 0
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 900.dp)) {
                        UrnetworkDesktopSettingsScreen(
                            termsAccepted = false,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.FAILED,
                                "engine failure detail",
                            ),
                            runtimeSupported = false,
                            onAcceptTerms = {
                                acceptanceAttempts++
                                false
                            },
                        )
                    }
                }
            }

            onNodeWithText(
                "Встроенный runtime поддерживает только Windows и Linux x64; " +
                    "на этой системе он недоступен.",
            ).assertIsDisplayed()
            onNodeWithText("Сеанс: ошибка").assertIsDisplayed()
            onNodeWithText("Ошибка. Подробности смотрите в журнале.").assertIsDisplayed()
            onAllNodesWithText("engine failure detail").assertCountEquals(0)

            onNodeWithTag("urnetwork_review_terms").performSemanticsAction(SemanticsActions.OnClick)
            onNodeWithText("Условия URnetwork").assertIsDisplayed()
            onNodeWithTag("urnetwork_accept_terms").performSemanticsAction(SemanticsActions.OnClick)

            onNodeWithText("Не удалось сохранить подтверждение условий.").assertIsDisplayed()
            onNodeWithText("Условия URnetwork").assertIsDisplayed()
            onNodeWithText("Отмена").performClick()
            onNodeWithText("Не удалось сохранить подтверждение условий.").assertDoesNotExist()
            runOnIdle { assertEquals(1, acceptanceAttempts) }
        }

    @Test
    fun `terms are saved only after explicit review and acceptance`() = runComposeUiTest {
        var acceptanceCount = 0
        setContent {
            OzeroDesktopTheme {
                UrnetworkDesktopSettingsScreen(
                    termsAccepted = false,
                    connection = UrnetworkDesktopConnection.Snapshot(
                        UrnetworkDesktopConnection.State.STOPPED,
                        null,
                    ),
                    runtimeSupported = true,
                    onAcceptTerms = {
                        acceptanceCount++
                        true
                    },
                )
            }
        }

        assertEquals(0, acceptanceCount)
        onNodeWithText("Условия ещё не подтверждены.").assertExists()
        onNodeWithText("Просмотреть и принять").performClick()
        onNodeWithText(
            "Продолжая, вы принимаете условия URnetwork.",
            substring = true,
        ).assertExists()
        assertEquals(0, acceptanceCount)

        onNodeWithTag("urnetwork_accept_terms").performClick()

        assertEquals(1, acceptanceCount)
    }

    @Test
    fun `fixed mode and privacy changes are real preferences and direct IP requires explicit confirmation`() =
        runComposeUiTest {
            var settings by mutableStateOf(UrnetworkDesktopPerformanceSettings())
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 900.dp)) {
                        UrnetworkDesktopSettingsScreen(
                            termsAccepted = true,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.STOPPED, null,
                            ),
                            runtimeSupported = true,
                            onAcceptTerms = { error("Terms already confirmed") },
                            performance = settings,
                            onPerformanceChange = {
                                settings = it
                                true
                            },
                        )
                    }
                }
            }
            onNodeWithTag("urnetwork-mode-auto").assertIsSelected()
            onNodeWithTag("urnetwork_toggle_fixed_ip").performClick()
            onNodeWithTag("urnetwork-mode-quality").assertIsSelected()
            onNodeWithTag("urnetwork_toggle_fixed_ip").assertIsOn()
            onNodeWithTag("urnetwork-mode-auto").performClick()
            onNodeWithTag("urnetwork_toggle_fixed_ip").assertIsOff()
            onNodeWithTag("urnetwork_toggle_enhanced_anonymization").assertIsOn().performClick()
            onNodeWithText("Разрешить прямой IP?").assertExists()
            runOnIdle { assertEquals(false, settings.allowDirect) }
            onNodeWithText("Отмена").performClick()
            onNodeWithTag("urnetwork_toggle_enhanced_anonymization").assertIsOn().performClick()
            onNodeWithTag("urnetwork_allow_direct_confirm").performClick()
            onNodeWithTag("urnetwork_toggle_enhanced_anonymization").assertIsOff()
            runOnIdle {
                assertEquals(UrnetworkDesktopWindow.AUTO, settings.window)
                assertEquals(true, settings.allowDirect)
            }
        }

    @Test
    fun `runtime and connection state are explicit and unsupported settings are disclosed`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                UrnetworkDesktopSettingsScreen(
                    termsAccepted = true,
                    connection = UrnetworkDesktopConnection.Snapshot(
                        UrnetworkDesktopConnection.State.CONNECTED,
                        null,
                    ),
                    runtimeSupported = true,
                    onAcceptTerms = { error("Terms are already accepted") },
                )
            }
        }

        onNodeWithText("URnetwork").assertDoesNotExist()
        onNodeWithText("Встроенный runtime доступен на Windows и Linux x64.").assertExists()
        onNodeWithText("Сеанс: подключён, сквозной трафик не подтверждён")
            .assertExists()
        onNodeWithText(
            "Выбор региона, проверка IP, баланс и статистика расшаренного трафика " +
                "пока недоступны в версии для ПК.",
        ).assertExists()
    }
}
