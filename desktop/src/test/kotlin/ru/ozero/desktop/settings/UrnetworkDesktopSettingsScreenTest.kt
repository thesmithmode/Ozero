package ru.ozero.desktop.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection

@OptIn(ExperimentalTestApi::class)
class UrnetworkDesktopSettingsScreenTest {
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
        onNodeWithText("Условия ещё не подтверждены.").assertIsDisplayed()
        onNodeWithText("Просмотреть и принять").performClick()
        onNodeWithText("Продолжая, вы принимаете условия URnetwork.").assertIsDisplayed()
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

        onNodeWithText("Встроенный runtime доступен на Windows и Linux x64.").assertIsDisplayed()
        onNodeWithText("Сеанс: подключён, сквозной трафик не подтверждён")
            .assertIsDisplayed()
        onNodeWithText(
            "Выбор региона, режима, фиксированного IP, " +
                "анонимизации, проверка IP, баланс и статистика " +
                "расшаренного трафика пока недоступны " +
                "в версии для ПК.",
        ).assertIsDisplayed()
    }
}
