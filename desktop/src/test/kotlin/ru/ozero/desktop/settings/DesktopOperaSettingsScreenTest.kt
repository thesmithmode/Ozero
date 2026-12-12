package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.opera.OperaDesktopServer
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState
import ru.ozero.desktop.engines.opera.OperaServerAddress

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
                        serverList = OperaDesktopServerListState(),
                        autoEnabled = false,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onCheckServers = {},
                        onSave = { region, selection, address ->
                            saved.value = Triple(region, selection, address)
                            true
                        },
                    )
                }
            }
        }

        onNodeWithText("Прокси Opera").assertIsDisplayed()
        onNodeWithText("Использовать в режиме «Авто»").assertIsDisplayed()
        onNodeWithText("Европа").assertIsDisplayed()
        onNodeWithText("Азия").assertIsDisplayed()
        onNodeWithText("Америка").assertIsDisplayed()
        onNodeWithText("Серверы региона").assertIsDisplayed()
        onNodeWithText("Первый доступный").assertIsDisplayed()
        onNodeWithText("Случайный").assertIsDisplayed()
        onNodeWithText("Самый быстрый").assertIsDisplayed()

        onNodeWithText("Азия").performClick()
        onNodeWithText("Случайный").performClick()
        onNodeWithText("Сохранить").performScrollTo().assertIsDisplayed().performClick()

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
                        serverList = OperaDesktopServerListState(),
                        autoEnabled = false,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onCheckServers = {},
                        onSave = { _, _, address ->
                            saveCalls.value++
                            saved.value = address
                            true
                        },
                    )
                }
            }
        }

        onNode(hasSetTextAction() and hasText("443")).performSemanticsAction(SemanticsActions.SetText) { action ->
            action(AnnotatedString("70000"))
        }
        onNodeWithText("Сохранить").performScrollTo().assertIsDisplayed().performClick()

        onNodeWithText("Проверьте сервер, IPv4 и порт (1–65535).")
            .assertExists()
        assertEquals(currentEndpoint, saved.value)
        assertEquals(0, saveCalls.value)
    }

    @Test
    fun `catalog refresh is explicit and selecting a listed server saves validated address`() = runComposeUiTest {
        val saved = mutableStateOf<String?>(null)
        val refreshes = mutableStateOf(0)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FASTEST",
                        serverAddress = saved.value,
                        serverList = OperaDesktopServerListState(
                            region = "EU",
                            servers = listOf(OperaDesktopServer("EU", "Europe", "eu.example", "192.0.2.7", 443)),
                        ),
                        autoEnabled = false,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onCheckServers = { refreshes.value++ },
                        onSave = { _, _, address ->
                            assertTrue(address?.let { OperaServerAddress.parse(it) } != null)
                            saved.value = address
                            true
                        },
                    )
                }
            }
        }

        assertEquals(0, refreshes.value)
        onNodeWithText("Загрузить список серверов").performClick()
        assertEquals(1, refreshes.value)
        onNodeWithText("eu.example").performClick()
        assertEquals("eu.example,192.0.2.7:443", saved.value)
    }

    @Test
    fun `failed auto save leaves manual draft and catalog failure keeps manual fallback visible`() = runComposeUiTest {
        val currentEndpoint = "vpn.example,198.51.100.8:443"
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FASTEST",
                        serverAddress = currentEndpoint,
                        serverList = OperaDesktopServerListState(region = "EU", failed = true),
                        autoEnabled = false,
                        saveError = "Не удалось сохранить настройки Opera Proxy.",
                        onAutoEnabledChange = {},
                        onCheckServers = {},
                        onSave = { _, _, _ -> false },
                    )
                }
            }
        }

        onNodeWithText("Имя сервера").assertIsDisplayed()
        onNodeWithText("IPv4-адрес").assertIsDisplayed()
        onNodeWithText("Порт").assertIsDisplayed()
        onNodeWithText("Не удалось получить список серверов. Можно сохранить адрес вручную или повторить проверку.")
            .assertIsDisplayed()
        onNodeWithText("Автовыбор").performClick()
        onNodeWithText("vpn.example").assertIsDisplayed()
    }

    @Test
    fun `catalog loading blocks duplicate refresh only for the loading region`() = runComposeUiTest {
        val requestedRegions = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FASTEST",
                        serverAddress = null,
                        serverList = OperaDesktopServerListState(region = "EU", loading = true),
                        autoEnabled = false,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onCheckServers = requestedRegions::add,
                        onSave = { _, _, _ -> true },
                    )
                }
            }
        }

        onNodeWithText("Проверяем серверы…").assertIsNotEnabled()
        onNodeWithText("Проверяем серверы выбранного региона…").assertIsDisplayed()
        onNodeWithText("Америка").performClick()
        onNodeWithText("Загрузить список серверов").assertIsDisplayed()
        onNodeWithText("Загрузить список серверов").performClick()

        assertEquals(listOf("AM"), requestedRegions)
    }

    @Test
    fun `empty catalog keeps manual fallback and successful auto selection clears its draft`() = runComposeUiTest {
        val savedAddresses = mutableListOf<String?>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FASTEST",
                        serverAddress = "vpn.example,198.51.100.8:443",
                        serverList = OperaDesktopServerListState(region = "EU"),
                        autoEnabled = false,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onCheckServers = {},
                        onSave = { _, _, address ->
                            savedAddresses += address
                            true
                        },
                    )
                }
            }
        }

        onNodeWithText("В этом регионе серверы не найдены.").assertIsDisplayed()
        onNodeWithText("Имя сервера").assertIsDisplayed()
        onNodeWithText("Автовыбор").performClick()

        assertEquals(listOf(null), savedAddresses)
        onNodeWithText("vpn.example").assertDoesNotExist()
        onNodeWithText("198.51.100.8").assertDoesNotExist()
        onNodeWithText("443").assertDoesNotExist()
    }

    @Test
    fun `save error remains visible while auto mode callback and selected mode are applied`() = runComposeUiTest {
        var autoEnabled: Boolean? = null
        val saved = mutableStateOf<Triple<String, String, String?>?>(null)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FASTEST",
                        serverAddress = null,
                        serverList = OperaDesktopServerListState(),
                        autoEnabled = false,
                        saveError = "Не удалось сохранить настройки Opera Proxy.",
                        onAutoEnabledChange = { autoEnabled = it },
                        onCheckServers = {},
                        onSave = { region, selection, address ->
                            saved.value = Triple(region, selection, address)
                            true
                        },
                    )
                }
            }
        }

        onNodeWithText("Не удалось сохранить настройки Opera Proxy.").assertIsDisplayed()
        onNode(isToggleable()).performClick()
        onNodeWithText("Случайный").performClick()
        onNodeWithText("Сохранить").performScrollTo().assertIsDisplayed().performClick()

        assertEquals(true, autoEnabled)
        assertEquals(Triple("EU", "RANDOM", null), saved.value)
    }

    @Test
    fun `partial manual endpoints override save errors until all fields are valid or cleared`() = runComposeUiTest {
        val saves = mutableListOf<String?>()
        val saveFailure = "Не удалось записать настройки"
        val invalid = "Проверьте сервер, IPv4 и порт (1–65535)."
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "FIRST",
                        serverAddress = "invalid",
                        serverList = OperaDesktopServerListState(),
                        autoEnabled = false,
                        saveError = saveFailure,
                        onAutoEnabledChange = {},
                        onCheckServers = {},
                        onSave = { _, _, address ->
                            saves += address
                            true
                        },
                    )
                }
            }
        }
        fun replace(label: String, value: String) {
            onNode(hasSetTextAction() and hasText(label)).performSemanticsAction(SemanticsActions.SetText) {
                assertTrue(it(AnnotatedString(value)))
            }
            onNodeWithText(invalid).assertDoesNotExist()
            onNodeWithText(saveFailure).assertExists()
        }
        fun save() {
            onNodeWithText("Сохранить").performScrollTo().performClick()
            waitForIdle()
        }
        listOf("Порт" to "65535", "IPv4-адрес" to "192.0.2.7", "Имя сервера" to "bad host").forEach { (label, text) ->
            replace(label, text)
            save()
            onNodeWithText(invalid).assertExists()
            onNodeWithText(saveFailure).assertDoesNotExist()
            assertTrue(saves.isEmpty())
        }
        replace("Имя сервера", " node.example ")
        save()
        listOf("Имя сервера", "IPv4-адрес", "Порт").forEach { replace(it, "") }
        save()
        assertEquals(listOf("node.example,192.0.2.7:65535", null), saves)
    }

    @Test
    fun `catalog groups fallback country codes and hides stale rows when changing region`() = runComposeUiTest {
        val catalog = OperaDesktopServerListState(
            region = "EU",
            servers = listOf(
                OperaDesktopServer("FR", "France", "a.example", "192.0.2.1", 443),
                OperaDesktopServer("DE", "", "", "192.0.2.2", 443),
                OperaDesktopServer("DE", "", "b.example", "192.0.2.3", 443),
            ),
        )
        val checks = mutableListOf<String>()
        val saves = mutableListOf<Pair<String, String?>>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopOperaSettingsScreen(
                        region = "EU",
                        selection = "RANDOM",
                        serverAddress = null,
                        serverList = catalog,
                        autoEnabled = true,
                        saveError = null,
                        onAutoEnabledChange = {},
                        onCheckServers = { checks += it },
                        onSave = { region, _, address ->
                            saves += region to address
                            true
                        },
                    )
                }
            }
        }
        val first = onNodeWithText("DE (2)").fetchSemanticsNode().boundsInRoot
        val second = onNodeWithText("France (1)").fetchSemanticsNode().boundsInRoot
        assertTrue(first.top < second.top)
        onNodeWithText("192.0.2.2:443").assertExists()
        onNodeWithText("Америка").performClick()
        onNodeWithText("DE (2)").assertDoesNotExist()
        onNodeWithText("b.example").assertDoesNotExist()
        onNodeWithText("Загрузить список серверов").performScrollTo().performClick()
        assertEquals(listOf("AM"), checks)
        onNodeWithText("Европа").performScrollTo().performClick()
        onNodeWithText("b.example").performScrollTo().performClick()
        assertEquals(listOf("EU" to "b.example,192.0.2.3:443"), saves)
    }
}
