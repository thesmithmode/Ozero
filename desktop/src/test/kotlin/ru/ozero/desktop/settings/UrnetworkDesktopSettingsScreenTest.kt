package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopBalance
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationItem
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopSharedTraffic
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow
import ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad
import ru.ozero.desktop.engines.urnetwork.parseUrnetworkDesktopLocations

@OptIn(ExperimentalTestApi::class)
class UrnetworkDesktopSettingsScreenTest {
    @Test
    fun `provide network selection is passed to the settings owner`() = runComposeUiTest {
        var selected by mutableStateOf(UrnetworkDesktopProvideNetwork.WIFI)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 900.dp)) {
                    UrnetworkDesktopSettingsScreen(
                        connection = UrnetworkDesktopConnection.Snapshot(
                            UrnetworkDesktopConnection.State.CONNECTED, null,
                        ),
                        runtimeSupported = true,
                        provideNetwork = selected,
                        onProvideNetworkChange = {
                            selected = it
                            true
                        },
                    )
                }
            }
        }
        for (key in listOf("wifi", "all", "desc")) {
            onNodeWithText(DesktopStrings.get("urnetwork_provide_network_mode_$key", "ru")).assertDoesNotExist()
        }
        onNodeWithText("В любой сети").performClick()
        runOnIdle { assertEquals(UrnetworkDesktopProvideNetwork.ALL, selected) }
        onNodeWithText("Только в нетарифицируемой сети").performClick()
        runOnIdle { assertEquals(UrnetworkDesktopProvideNetwork.WIFI, selected) }
    }

    @Test
    fun `supported platform with failed session does not claim runtime availability`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 900.dp)) {
                    UrnetworkDesktopSettingsScreen(
                        connection = UrnetworkDesktopConnection.Snapshot(
                            UrnetworkDesktopConnection.State.FAILED,
                            "engine failure detail",
                        ),
                        runtimeSupported = true,
                    )
                }
            }
        }

        onNodeWithText("Встроенный runtime доступен на Windows и Linux x64.").assertDoesNotExist()
        onNodeWithText("Сеанс: ошибка").assertDoesNotExist()
        onNodeWithText("Ошибка. Подробности смотрите в журнале.").assertDoesNotExist()
    }

    @Test
    fun `fixed mode and privacy changes update preferences immediately`() =
        runComposeUiTest {
            var settings by mutableStateOf(UrnetworkDesktopPerformanceSettings())
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 900.dp)) {
                        UrnetworkDesktopSettingsScreen(
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.STOPPED, null,
                            ),
                            runtimeSupported = true,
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
            onNodeWithTag("urnetwork_toggle_enhanced_anonymization").assertIsOff()
            runOnIdle {
                assertEquals(UrnetworkDesktopWindow.AUTO, settings.window)
                assertEquals(true, settings.allowDirect)
            }
        }

    @Test
    fun `mode controls follow the performance edit guard without disabling unrelated actions`() = runComposeUiTest {
        var editable by mutableStateOf(false)
        var settings by mutableStateOf(UrnetworkDesktopPerformanceSettings())
        var writes = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 900.dp)) {
                    UrnetworkDesktopSettingsScreen(
                        connection = UrnetworkDesktopConnection.Snapshot(
                            UrnetworkDesktopConnection.State.STOPPED,
                            null,
                        ),
                        runtimeSupported = true,
                        performance = settings,
                        performanceEditable = editable,
                        onPerformanceChange = {
                            settings = it
                            writes++
                            true
                        },
                    )
                }
            }
        }
        val modes = listOf("auto", "quality", "speed").map { onNodeWithTag("urnetwork-mode-$it") }
        val fixed = onNodeWithTag("urnetwork_toggle_fixed_ip")
        val anonymization = onNodeWithTag("urnetwork_toggle_enhanced_anonymization")
        val controls = modes + listOf(fixed, anonymization)
        val independent = listOf(onNodeWithTag("urnetwork_check_ip"), onNodeWithText("В любой сети"))
        controls.forEach { it.assertIsNotEnabled() }
        independent.forEach { it.assertIsEnabled() }
        fixed.performMouseInput { click() }
        anonymization.performMouseInput { click() }
        modes.last().performMouseInput { click() }
        runOnIdle {
            assertEquals(0, writes)
            assertEquals(UrnetworkDesktopPerformanceSettings(), settings)
            editable = true
        }
        controls.forEach { it.assertIsEnabled() }
        independent.forEach { it.assertIsEnabled() }
        fixed.performMouseInput { click() }
        anonymization.performMouseInput { click() }
        fixed.assertIsOn()
        anonymization.assertIsOff()
        runOnIdle {
            assertEquals(2, writes)
            assertEquals(UrnetworkDesktopWindow.QUALITY, settings.window)
            assertEquals(true, settings.allowDirect)
        }
    }

    @Test
    fun `runtime and connection state are explicit and unsupported settings are disclosed`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                UrnetworkDesktopSettingsScreen(
                    connection = UrnetworkDesktopConnection.Snapshot(
                        UrnetworkDesktopConnection.State.CONNECTED,
                        null,
                    ),
                    runtimeSupported = true,
                )
            }
        }

        onNodeWithText("URnetwork").assertIsDisplayed()
        onNodeWithTag("urnetwork_runtime_card").assertDoesNotExist()
        val limitation = "Неоплаченный трафик по данным сервиса, не локальный трафик ПК. " +
            "Предоставление трафика и история пока недоступны."
        onNodeWithText(limitation).assertDoesNotExist()
    }

    @Test
    fun `IP check opens without an extra dialog`() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 1200.dp)) {
                        UrnetworkDesktopSettingsScreen(
                            runtimeSupported = true,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.STOPPED, null,
                            ),
                        )
                    }
                }
            }
        }
        onNodeWithTag("urnetwork_check_ip").assertIsDisplayed()
        onNodeWithTag("urnetwork_check_ip").performClick()
        onNodeWithText("Условия URnetwork").assertDoesNotExist()
        runOnIdle { assertEquals(listOf("https://ur.io/ip"), opened) }
    }

    @Test
    fun `IP check opens only on a deliberate click and traffic remains available`() = runComposeUiTest {
        val opened = mutableListOf<String>()
        var trafficOpens = 0
        var services by mutableStateOf(UrnetworkDesktopServices(null))
        var connection by mutableStateOf(UrnetworkDesktopConnection.State.VERIFIED)
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 760.dp)) {
                        UrnetworkDesktopSettingsScreen(
                            runtimeSupported = true,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                connection, null,
                            ),
                            onOpenSharedTraffic = { trafficOpens++ },
                            services = services,
                        )
                    }
                }
            }
        }
        val scroll = onNodeWithTag("urnetwork_desktop_settings")
        scroll.performScrollToNode(hasText(DesktopStrings.get("urnetwork_shared_traffic_title", "ru")))
        onNodeWithText(DesktopStrings.get("urnetwork_shared_traffic_title", "ru")).assertHasClickAction().performClick()
        runOnIdle { assertEquals(1, trafficOpens) }
        onNodeWithText("Загружаем статистику…").assertDoesNotExist()
        onNodeWithTag("urnetwork_shared_traffic_value", useUnmergedTree = true).assertDoesNotExist()
        runOnIdle {
            assertEquals(emptyList<String>(), opened)
            services = services.copy(
                sharedTraffic = UrnetworkDesktopSharedTraffic(0, false),
                sharedTrafficLoad = UrnetworkServiceLoad.READY,
            )
        }
        scroll.performScrollToNode(hasText(DesktopStrings.get("urnetwork_shared_traffic_title", "ru")))
        onNodeWithTag("urnetwork_shared_traffic_value", useUnmergedTree = true).assertIsDisplayed()
        scroll.performScrollToNode(hasTestTag("urnetwork_check_ip"))
        onNodeWithTag("urnetwork_check_ip").performScrollTo().assertIsDisplayed().performClick()
        runOnIdle {
            assertEquals(listOf("https://ur.io/ip"), opened)
            connection = UrnetworkDesktopConnection.State.STOPPED
        }
        onNodeWithText(DesktopStrings.get("urnetwork_balance_empty", "ru")).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("urnetwork_location_connect_first", "ru")).assertIsDisplayed()
        onNodeWithText("0 МБ").assertExists()
        onNodeWithTag("urnetwork_shared_traffic_value", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `actual balance and geographic locations are selectable without pretending to change the active session`() =
        runComposeUiTest {
            val germany =
                UrnetworkDesktopLocationChoice("11111111-1111-4111-8111-111111111111", "Germany", "country", "DE")
            var chosen by mutableStateOf<UrnetworkDesktopLocationChoice?>(null)
            var query by mutableStateOf("")
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 760.dp)) {
                        UrnetworkDesktopSettingsScreen(
                            runtimeSupported = true,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.VERIFIED, null,
                            ),
                            services = UrnetworkDesktopServices(
                                selectedLocation = null,
                                locations = listOf(UrnetworkDesktopLocationItem(germany, 15)),
                                locationLoad = UrnetworkServiceLoad.READY,
                                balance = UrnetworkDesktopBalance(0, 20, 5, 25, false),
                                balanceLoad = UrnetworkServiceLoad.READY,
                            ),
                            selectedLocation = chosen,
                            locationQuery = UrnetworkDesktopLocationQuery(query) { query = it },
                            onLocationChange = {
                                chosen = it
                                true
                            },
                        )
                    }
                }
            }
            val scroll = onNodeWithTag("urnetwork_desktop_settings")
            scroll.performScrollToNode(hasText(DesktopStrings.get("urnetwork_balance_title", "ru")))
            onNodeWithText(DesktopStrings.get("urnetwork_balance_title", "ru")).assertIsDisplayed()
            scroll.performScrollToNode(hasTestTag("urnetwork-location-search"))
            onNodeWithTag("urnetwork-location-search").performTextInput("Germany")
            runOnIdle { assertEquals("Germany", query) }
            val tag = "urnetwork-location-${germany.id}"
            scroll.performScrollToNode(hasTestTag(tag))
            onNodeWithTag(tag).performClick().assertIsSelected()
            runOnIdle { assertEquals(germany, chosen) }
            onNodeWithText("При следующем подключении: Germany").assertDoesNotExist()
            onNodeWithTag("urnetwork-location-search").performTextClearance()
            scroll.performScrollToNode(hasTestTag("urnetwork-location-auto"))
            onNodeWithTag("urnetwork-location-auto").performClick().assertIsSelected()
            runOnIdle { assertEquals(null, chosen) }
        }

    @Test
    fun `SDK matches stay separate from locations and select their own identity`() = runComposeUiTest {
        fun place(number: Long, name: String, type: String) =
            UrnetworkDesktopLocationChoice(java.util.UUID(0, number).toString(), name, type, "DE")
        val match = place(1, "Berlin", "city")
        val country = place(2, "Germany", "country")
        val region = place(3, "Bavaria", "region")
        val city = place(4, "Munich", "city")
        val payload = JSONObject()
            .put("BestMatches", JSONArray().put(JSONObject(match.nativeJson())))
            .put("Countries", JSONArray().put(JSONObject(country.nativeJson())))
            .put("Regions", JSONArray().put(JSONObject(region.nativeJson())))
            .put(
                "Cities",
                JSONArray().put(
                    JSONObject(city.nativeJson())
                        .put("provider_count", 17).put("stable", false).put("strong_privacy", true),
                ),
            )
        val services = UrnetworkDesktopServices(
            selectedLocation = null,
            locations = parseUrnetworkDesktopLocations(payload.toString()),
            locationLoad = UrnetworkServiceLoad.READY,
        )
        var selected by mutableStateOf<UrnetworkDesktopLocationChoice?>(null)
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 720.dp)) {
                    UrnetworkDesktopSettingsScreen(
                        runtimeSupported = true,
                        connection = UrnetworkDesktopConnection.Snapshot(
                            UrnetworkDesktopConnection.State.VERIFIED, null,
                        ),
                        services = services,
                        locationQuery = UrnetworkDesktopLocationQuery("e"),
                        selectedLocation = selected,
                        onLocationChange = {
                            selected = it
                            true
                        },
                    )
                }
            }
        }
        val list = onNodeWithTag("urnetwork_desktop_settings")
        list.performScrollToIndex(2)
        onNodeWithTag("urnetwork-location-auto").assertDoesNotExist()
        val order = listOf("Top matches", "Berlin", "Germany", "Regions", "Bavaria", "Cities", "Munich")
        val positions = order.map { onNodeWithText(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top }
        assertEquals(positions.sorted(), positions)
        for (detail in listOf("17", "☁️", "🕶️")) {
            onNode(hasText("Munich") and hasText(detail)).assertIsDisplayed()
        }
        for (location in listOf(match, country, region, city)) {
            onNodeWithText(location.name).performClick().assertIsSelected()
            runOnIdle { assertEquals(location, selected) }
        }
    }
}
