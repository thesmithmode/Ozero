package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.opera.OperaDesktopServer
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState

@OptIn(ExperimentalTestApi::class)
class DesktopOperaSettingsScreenTest {
    private data class Saved(val region: String, val selection: String, val address: String?)

    @Composable
    private fun Screen(
        region: String = "EU",
        selection: String = "FASTEST",
        serverAddress: String? = null,
        serverList: OperaDesktopServerListState = OperaDesktopServerListState(region = "EU"),
        autoEnabled: Boolean = false,
        saveError: String? = null,
        onAutoEnabledChange: (Boolean) -> Unit = {},
        onCheckServers: (String) -> Unit = {},
        onSave: (String, String, String?) -> Boolean = { _, _, _ -> true },
    ) {
        OzeroDesktopTheme {
            Box(Modifier.size(700.dp, 900.dp)) {
                DesktopOperaSettingsScreen(
                    region = region,
                    selection = selection,
                    serverAddress = serverAddress,
                    serverList = serverList,
                    autoEnabled = autoEnabled,
                    saveError = saveError,
                    onAutoEnabledChange = onAutoEnabledChange,
                    onCheckServers = onCheckServers,
                    onSave = onSave,
                )
            }
        }
    }

    @Test
    fun `Android texts are shown and region and mode choices are saved immediately with stable ids`() =
        runComposeUiTest {
            val saved = mutableListOf<Saved>()
            var region by mutableStateOf("EU")
            var selection by mutableStateOf("FASTEST")
            setContent {
                Screen(
                    region = region,
                    selection = selection,
                    serverList = OperaDesktopServerListState(region = region),
                    onSave = { newRegion, newSelection, address ->
                        saved += Saved(newRegion, newSelection, address)
                        region = newRegion
                        selection = newSelection
                        true
                    },
                )
            }

            onNodeWithText("VPN и SOCKS5 через Opera. TCP и DNS через Cloudflare DoH; остальной UDP не поддерживается.")
                .assertIsDisplayed()
            onNodeWithText("Использовать в авторежиме").assertIsDisplayed()
            listOf(
                "Регион", "Европа", "Азия", "Америка", "Выбор сервера", "Автоматически", "Первый доступный",
                "Случайный", "Самый быстрый", "Серверы региона", "Серверы не найдены"
            ).forEach {
                onNodeWithText(it).assertIsDisplayed()
            }
            onNodeWithText("Самый быстрый").assertIsSelected()
            onNodeWithText("Случайный").assertIsNotSelected()
            // No manual endpoint form: Android offers only the region catalog.
            onNode(hasSetTextAction()).assertDoesNotExist()
            onNodeWithText("Сохранить").assertDoesNotExist()

            onNodeWithText("Европа").performClick()
            onNodeWithText("Азия").performClick()
            onNodeWithText("Случайный").performClick()
            onNodeWithText("Случайный").assertIsSelected()
            onNodeWithText("Самый быстрый").assertIsNotSelected()

            assertEquals(listOf(Saved("AS", "FASTEST", null), Saved("AS", "RANDOM", null)), saved)
        }

    @Test
    fun `changing region clears the pinned address while selecting the current region leaves it alone`() =
        runComposeUiTest {
            val saved = mutableListOf<Saved>()
            setContent {
                Screen(
                    region = "EU",
                    selection = "FIRST",
                    serverAddress = "old.example,192.0.2.7:443",
                    onSave = { region, selection, address ->
                        saved += Saved(region, selection, address)
                        true
                    },
                )
            }
            onNodeWithText("Европа").performClick()
            assertTrue(saved.isEmpty())
            onNodeWithText("Азия").performClick()
            assertEquals(listOf(Saved("AS", "FIRST", null)), saved)
        }

    @Test
    fun `a region without a fresh catalog is checked automatically like Android`() = runComposeUiTest {
        val checks = mutableListOf<String>()
        var region by mutableStateOf("EU")
        var list by mutableStateOf(OperaDesktopServerListState())
        setContent {
            Screen(
                region = region,
                serverList = list,
                onCheckServers = { requested ->
                    checks += requested
                    list = OperaDesktopServerListState(region = requested, loading = true)
                },
                onSave = { newRegion, _, _ ->
                    region = newRegion
                    true
                },
            )
        }

        waitForIdle()
        onNodeWithText("Проверяем серверы…").assertIsDisplayed()
        onNodeWithText("Америка").performClick()
        waitForIdle()

        assertEquals(listOf("EU", "AM"), checks)
    }

    @Test
    fun `failed catalog offers a retry and empty catalog explains it`() = runComposeUiTest {
        val checks = mutableListOf<String>()
        var list by mutableStateOf(OperaDesktopServerListState(region = "EU", failed = true))
        setContent { Screen(serverList = list, onCheckServers = { checks += it }) }

        onNodeWithText("Не удалось получить список серверов").assertIsDisplayed()
        onNodeWithText("Проверить серверы").performClick()
        assertEquals(listOf("EU"), checks)
        onNodeWithText("Серверы не найдены").assertDoesNotExist()

        list = OperaDesktopServerListState(region = "EU")
        onNodeWithText("Серверы не найдены").assertIsDisplayed()
        onNodeWithText("Проверить серверы").assertDoesNotExist()
    }

    @Test
    fun `catalog groups by country, a picked server is saved and auto selection clears it`() = runComposeUiTest {
        val catalog = OperaDesktopServerListState(
            region = "EU",
            servers = listOf(
                OperaDesktopServer("FR", "France", "a.example", "192.0.2.1", 443),
                OperaDesktopServer("DE", "", "", "192.0.2.2", 443),
                OperaDesktopServer("DE", "", "b.example", "192.0.2.3", 443),
            ),
        )
        val saved = mutableListOf<Saved>()
        var address by mutableStateOf<String?>(null)
        setContent {
            Screen(
                selection = "RANDOM",
                serverAddress = address,
                serverList = catalog,
                onSave = { region, selection, newAddress ->
                    saved += Saved(region, selection, newAddress)
                    address = newAddress
                    true
                },
            )
        }

        val first = onNodeWithText("DE (2)").fetchSemanticsNode().boundsInRoot
        val second = onNodeWithText("France (1)").fetchSemanticsNode().boundsInRoot
        assertTrue(first.top < second.top)
        onNodeWithText("192.0.2.2:443").assertExists()
        onNodeWithText("b.example").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Выбран сервер: 192.0.2.3:443").assertIsDisplayed()
        // Mode chips are shown only for automatic selection, as on Android.
        onNodeWithText("Случайный").assertDoesNotExist()
        onNodeWithText("Автоматически").performClick()
        waitForIdle()
        onNodeWithText("Случайный").assertIsDisplayed()

        assertEquals(
            listOf(Saved("EU", "RANDOM", "b.example,192.0.2.3:443"), Saved("EU", "RANDOM", null)),
            saved,
        )
    }

    @Test
    fun `save error stays visible and the auto mode switch reports changes`() = runComposeUiTest {
        var autoEnabled: Boolean? = null
        val saved = mutableListOf<Saved>()
        setContent {
            Screen(
                saveError = "Не удалось сохранить настройки Opera Proxy.",
                onAutoEnabledChange = { autoEnabled = it },
                onSave = { region, selection, address ->
                    saved += Saved(region, selection, address)
                    false
                },
            )
        }

        onNodeWithText("Не удалось сохранить настройки Opera Proxy.").assertIsDisplayed()
        onNode(isToggleable()).performClick()
        onNodeWithText("Первый доступный").performClick()

        assertEquals(true, autoEnabled)
        assertEquals(listOf(Saved("EU", "FIRST", null)), saved)
    }
}
