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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopBalance
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationItem
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopSharedTraffic
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow
import ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad

@OptIn(ExperimentalTestApi::class)
class UrnetworkDesktopSettingsScreenTest {
    @Test
    fun `supported platform with failed session does not claim runtime availability`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 900.dp)) {
                    UrnetworkDesktopSettingsScreen(
                        termsAccepted = true,
                        connection = UrnetworkDesktopConnection.Snapshot(
                            UrnetworkDesktopConnection.State.FAILED,
                            "engine failure detail",
                        ),
                        runtimeSupported = true,
                        onAcceptTerms = { true },
                    )
                }
            }
        }

        onNodeWithText("Встроенный runtime доступен на Windows и Linux x64.").assertDoesNotExist()
        onNodeWithText("Сеанс: ошибка").assertIsDisplayed()
        onNodeWithText("Ошибка. Подробности смотрите в журнале.").assertIsDisplayed()
    }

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

            onNodeWithTag("urnetwork_desktop_settings").performScrollToNode(hasTestTag("urnetwork_check_ip"))
            onNodeWithTag("urnetwork_check_ip").assertIsNotEnabled()
            onNodeWithTag("urnetwork_desktop_settings").performScrollToNode(hasTestTag("urnetwork_review_terms"))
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
            onNodeWithTag("urnetwork_desktop_settings").performScrollToNode(hasTestTag("urnetwork-mode-auto"))
            onNodeWithTag("urnetwork-mode-auto").performScrollTo().assertIsSelected()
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
    fun `connected URnetwork shows traffic without desktop runtime notices`() = runComposeUiTest {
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
        onNodeWithTag("urnetwork_runtime_card").assertDoesNotExist()
        val limitation = "Неоплаченный трафик по данным сервиса, не локальный трафик ПК. " +
            "Предоставление трафика и история пока недоступны."
        val title = DesktopStrings.get("urnetwork_shared_traffic_title", "ru")
        onNodeWithTag("urnetwork_desktop_settings").performScrollToNode(hasText(title))
        onNodeWithText(title).performScrollTo().assertIsDisplayed().assertHasNoClickAction()
        onNodeWithTag("urnetwork_shared_traffic_value").assertDoesNotExist()
        onNodeWithText(limitation).assertDoesNotExist()
    }

    @Test
    fun `IP check remains disabled until terms are accepted`() = runComposeUiTest {
        val opened = mutableListOf<String>()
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
                            termsAccepted = false,
                            runtimeSupported = true,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.STOPPED, null,
                            ),
                            onAcceptTerms = { false },
                        )
                    }
                }
            }
        }
        onNodeWithTag("urnetwork_desktop_settings").performScrollToNode(hasTestTag("urnetwork_check_ip"))
        onNodeWithTag("urnetwork_check_ip").assertIsNotEnabled()
        runOnIdle { assertEquals(emptyList<String>(), opened) }
    }

    @Test
    fun `IP check opens only on a deliberate click and unknown traffic is not displayed as zero`() = runComposeUiTest {
        val opened = mutableListOf<String>()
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
                            termsAccepted = true, runtimeSupported = true,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                connection, null,
                            ),
                            onAcceptTerms = { false }, services = services,
                        )
                    }
                }
            }
        }
        val scroll = onNodeWithTag("urnetwork_desktop_settings")
        scroll.performScrollToNode(hasText("Загружаем статистику…"))
        onNodeWithText(DesktopStrings.get("urnetwork_shared_traffic_title", "ru")).assertHasNoClickAction()
        onNodeWithTag("urnetwork_shared_traffic_value").assertDoesNotExist()
        runOnIdle {
            assertEquals(emptyList<String>(), opened)
            services = services.copy(
                sharedTraffic = UrnetworkDesktopSharedTraffic(0, false),
                sharedTrafficLoad = UrnetworkServiceLoad.READY,
            )
        }
        scroll.performScrollToNode(hasTestTag("urnetwork_shared_traffic_value"))
        onNodeWithTag("urnetwork_shared_traffic_value").performScrollTo().assertIsDisplayed()
        scroll.performScrollToNode(hasTestTag("urnetwork_check_ip"))
        onNodeWithTag("urnetwork_check_ip").performScrollTo().assertIsDisplayed().performClick()
        runOnIdle {
            assertEquals(listOf("https://ur.io/ip"), opened)
            connection = UrnetworkDesktopConnection.State.STOPPED
        }
        scroll.performScrollToNode(hasText("Нет данных"))
        onNodeWithTag("urnetwork_shared_traffic_value").assertDoesNotExist()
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
                            termsAccepted = true,
                            runtimeSupported = true,
                            connection = UrnetworkDesktopConnection.Snapshot(
                                UrnetworkDesktopConnection.State.VERIFIED, null,
                            ),
                            onAcceptTerms = { error("Already accepted") },
                            services = UrnetworkDesktopServices(
                                selectedLocation = null,
                                locations = listOf(UrnetworkDesktopLocationItem(germany, 15)),
                                locationLoad = UrnetworkServiceLoad.READY,
                                balance = UrnetworkDesktopBalance(0, 20, 5, 25, false),
                                balanceLoad = UrnetworkServiceLoad.READY,
                            ),
                            selectedLocation = chosen,
                            locationQuery = query,
                            onLocationQueryChange = { query = it },
                            onLocationChange = {
                                chosen = it
                                true
                            },
                        )
                    }
                }
            }
            val scroll = onNodeWithTag("urnetwork_desktop_settings")
            scroll.performScrollToNode(hasText("0 B"))
            onNodeWithText("0 B").assertIsDisplayed()
            onNodeWithText("20 B").assertIsDisplayed()
            scroll.performScrollToNode(hasTestTag("urnetwork-location-search"))
            onNodeWithTag("urnetwork-location-search").performTextInput("Germany")
            runOnIdle { assertEquals("Germany", query) }
            val tag = "urnetwork-location-${germany.id}"
            scroll.performScrollToNode(hasTestTag(tag))
            onNodeWithTag(tag).performClick().assertIsSelected()
            runOnIdle { assertEquals(germany, chosen) }
            scroll.performScrollToNode(hasText("При следующем подключении: Germany"))
            onNodeWithText("При следующем подключении: Germany").assertIsDisplayed()
            scroll.performScrollToNode(hasTestTag("urnetwork-location-auto"))
            onNodeWithTag("urnetwork-location-auto").performClick().assertIsSelected()
            runOnIdle { assertEquals(null, chosen) }
        }
}
