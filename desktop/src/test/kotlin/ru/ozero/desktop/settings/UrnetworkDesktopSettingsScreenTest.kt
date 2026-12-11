package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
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
            "Выбор региона, режима, фиксированного IP, " +
                "анонимизации, проверка IP, баланс и статистика " +
                "расшаренного трафика пока недоступны " +
                "в версии для ПК.",
        ).assertExists()
    }
}
