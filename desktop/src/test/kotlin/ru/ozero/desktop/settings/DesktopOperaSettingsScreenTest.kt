package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopOperaSettingsScreenTest {
    @Test
    fun `settings labels are Russian while saved ids stay stable`() = runComposeUiTest {
        val saved = mutableStateOf<Triple<String, String, String?>?>(null)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 700.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FASTEST",
                        serverAddress = null,
                        autoEnabled = false,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onSave = { region, selection, address -> saved.value = Triple(region, selection, address) },
                    )
                }
            }
        }

        onNodeWithText("Прокси Opera").assertIsDisplayed()
        onNodeWithText("Использовать в режиме «Авто»").assertIsDisplayed()
        onNodeWithText("доменное имя").assertIsDisplayed()
        onNodeWithText("Европа").assertIsDisplayed()
        onNodeWithText("Азия").assertIsDisplayed()
        onNodeWithText("Америка").assertIsDisplayed()
        onNodeWithText("Первый доступный").assertIsDisplayed()
        onNodeWithText("Случайный").assertIsDisplayed()
        onNodeWithText("Самый быстрый").assertIsDisplayed()

        onNodeWithText("Азия").performClick()
        onNodeWithText("Случайный").performClick()
        onNodeWithText("Сохранить").performClick()

        assertEquals(Triple("AS", "RANDOM", null), saved.value)
    }

    @Test
    fun `invalid endpoint edit does not replace current saved endpoint`() = runComposeUiTest {
        val currentEndpoint = "vpn.example,198.51.100.8:443"
        val saved = mutableStateOf<String?>(currentEndpoint)
        val saveCalls = mutableStateOf(0)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FASTEST",
                        serverAddress = saved.value,
                        autoEnabled = false,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onSave = { _, _, address ->
                            saveCalls.value++
                            saved.value = address
                        },
                    )
                }
            }
        }

        onNode(hasSetTextAction() and hasText("443")).performSemanticsAction(SemanticsActions.SetText) { action ->
            action(AnnotatedString("70000"))
        }
        onNodeWithText("Сохранить").performClick()

        onNodeWithText("Проверьте сервер, IPv4 и порт (1–65535).")
            .assertExists()
        assertEquals(currentEndpoint, saved.value)
        assertEquals(0, saveCalls.value)
    }
}
