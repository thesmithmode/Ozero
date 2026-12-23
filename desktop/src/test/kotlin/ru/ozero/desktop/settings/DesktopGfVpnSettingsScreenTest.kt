package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopGfVpnSettingsScreenTest {
    private val links = listOf(
        "trojan://pw@de.example:443#🇩🇪 Berlin",
        "hy2://pw@nl.example:443#🇳🇱 Amsterdam",
        "trojan://pw@x.example:443#Plain",
    )
    private val nodes = GfVpnShareLinks.parseAll(links.joinToString(separator = "\n"))

    @Test
    fun presentationCoversEveryConnectionState() {
        val expected = mapOf(
            DesktopVpnController.State.STOPPED to DesktopGfVpnPresentation("Отключено", true, "Подключить gfVPN"),
            DesktopVpnController.State.STARTING to DesktopGfVpnPresentation("Подключение…", null, "Подключение…"),
            DesktopVpnController.State.ACTIVE_UNVERIFIED to
                DesktopGfVpnPresentation("Проверка подключения…", false, "Отключить gfVPN"),
            DesktopVpnController.State.VERIFIED to
                DesktopGfVpnPresentation("Подключено; внешний трафик проверен", false, "Отключить gfVPN"),
            DesktopVpnController.State.STOPPING to DesktopGfVpnPresentation("Отключение…", null, "Отключение…"),
            DesktopVpnController.State.FAILED to
                DesktopGfVpnPresentation("Ошибка соединения", false, "Завершить отключение"),
        )
        DesktopVpnController.State.entries.forEach { assertEquals(expected[it], desktopGfVpnPresentation(it), it.name) }
    }

    @Test
    fun latencyLabelsDistinguishMeasuredUnreachableAndUdpNodes() {
        val (tcp, udp, plain) = nodes
        val latencies = mapOf(
            tcp.key to 42L,
            udp.key to GfVpnTcpLatencyProbe.UDP_UNMEASURED,
            plain.key to null,
        )
        assertEquals("42 мс", desktopGfVpnLatencyLabel(tcp, latencies))
        assertEquals("UDP", desktopGfVpnLatencyLabel(udp, latencies))
        assertEquals("недоступен", desktopGfVpnLatencyLabel(plain, latencies))
        assertNull(desktopGfVpnLatencyLabel(tcp, emptyMap()))
        assertEquals("9999 мс", desktopGfVpnLatencyLabel(tcp, mapOf(tcp.key to GfVpnTcpLatencyProbe.UDP_UNMEASURED)))
    }

    @Test
    fun emptyCatalogExplainsSetupAndDisablesConnectAndRefresh() = runComposeUiTest {
        setContent { Screen(GfVpnV2Settings(), emptyList()) }
        onAllNodesWithText("gfVPN").assertCountEquals(1)
        onNodeWithText("Добавьте ссылку на сервер или подписку.").assertIsDisplayed()
        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
        onNodeWithText("Обновить подписки").performScrollTo().assertIsNotEnabled()
        onNodeWithText("Сохранить").assertIsNotEnabled()
    }

    @Test
    fun savedSubscriptionCanConnectBeforeItsFirstRefreshButInvalidSourceCannot() = runComposeUiTest {
        val source = GfVpnV2Settings(subscriptionUrls = listOf("https://fixture.example.invalid/sub"))
        var settings by mutableStateOf(source)
        var connected = 0
        setContent {
            Screen(settings, emptyList(), onConnect = { connected++ })
        }
        onNodeWithText("Подключить gfVPN").assertIsEnabled().performClick()
        assertEquals(1, connected)
        onNodeWithText("Подключитесь или обновите подписки, чтобы загрузить серверы.").assertIsDisplayed()
        settings = GfVpnV2Settings(subscriptionUrls = listOf("invalid"))
        waitForIdle()
        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
        onNodeWithText("Добавьте ссылку на сервер или подписку.").assertIsDisplayed()
    }

    @Test
    fun backgroundRefreshDoesNotBlockCachedConnectOrEditing() = runComposeUiTest {
        val requests = mutableListOf<String>()
        setContent {
            Screen(
                GfVpnV2Settings(manualLinks = links.first(), subscriptionUrls = listOf("https://fixture.example/sub")),
                nodes.take(1),
                autoRefreshPending = true,
                onConnect = { requests += "connect" },
                onRefresh = { requests += "refresh" },
            )
        }
        onNodeWithText("Подключить gfVPN").assertIsEnabled().performClick()
        onNodeWithText("Обновить подписки").performScrollTo().assertIsNotEnabled()
        assertEquals(listOf("connect"), requests)
        onNodeWithText("Подписки обновляются в фоне.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun serverListSelectsAutoCountryOrNodeAndMeasuresLatency() = runComposeUiTest {
        val selected = mutableListOf<String>()
        var measured = 0
        var connected = 0
        setContent {
            Screen(
                GfVpnV2Settings(manualLinks = links.joinToString(separator = "\n"), selection = "auto"),
                nodes,
                latencies = mapOf(nodes[0].key to 12L),
                message = "Готово",
                error = "Сбой источника",
                onSelect = { selected += it },
                onMeasure = { measured++ },
                onConnect = { connected++ },
            )
        }
        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "auto").assertIsSelected()
        onNodeWithText("Страна: DE").assertIsDisplayed()
        onNodeWithText("Страна: NL").assertIsDisplayed()
        onNodeWithText("🇩🇪 Berlin · trojan · 12 мс", substring = true).assertIsDisplayed()
        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "country:NL").performClick()
        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + nodes[2].key).performScrollTo().performClick()
        assertEquals(listOf("country:NL", nodes[2].key), selected)
        onNodeWithText("Проверить задержку").performScrollTo().performClick()
        assertEquals(1, measured)
        onNodeWithText("Подключить gfVPN").performClick()
        assertEquals(1, connected)
        onNodeWithText("Готово").performScrollTo().assertIsDisplayed()
        onNodeWithText("Сбой источника").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun editingRequiresSaveBeforeConnectAndSavesTrimmedSources() = runComposeUiTest {
        val saved = mutableListOf<GfVpnV2Settings>()
        var refreshed = 0
        val kept = GfVpnCachedLink(links[0], "sub:https://sub.example/a")
        val removed = GfVpnCachedLink(links[2], "sub:https://sub.example/old")
        val initial = GfVpnV2Settings(
            manualLinks = links[0],
            subscriptionUrls = listOf("https://sub.example/a", "https://sub.example/old"),
            cachedLinks = listOf(kept, removed),
        )
        var settings by mutableStateOf(initial)
        setContent {
            Screen(
                settings,
                nodes.take(1),
                onSave = {
                    saved += it
                    settings = it
                },
                onRefresh = { refreshed++ },
            )
        }
        onNodeWithText("Обновить подписки").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, refreshed)
        setText("Адреса подписок (по одному на строку)", " https://sub.example/a \n\n https://sub.example/b ")
        setText(
            "Источник get_config: url;front;pubkey (необязательно)",
            " https://api.example/get_config;front.example; ",
        )
        setText("Ключ доступа к get_config (необязательно)", " secret ")
        setText("Ссылки серверов (по одной на строку)", " " + links[1] + " ")
        onNodeWithText("Сохраните изменения перед подключением.").performScrollTo().assertIsDisplayed()
        onNodeWithText("Подключить gfVPN").performScrollTo().assertIsNotEnabled()
        onNodeWithText("Обновить подписки").performScrollTo().assertIsNotEnabled()
        onNodeWithText("Сохранить").performScrollTo().assertIsEnabled().performClick()
        assertEquals(
            initial.copy(
                manualLinks = links[1],
                subscriptionUrls = listOf("https://sub.example/a", "https://sub.example/b"),
                backendSpec = "https://api.example/get_config;front.example;",
                backendApiKey = "secret",
                cachedLinks = listOf(kept),
            ),
            saved.single(),
        )
        onNodeWithText("Сохранить").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun sharedPolicyExplainsWhyIndividualDisconnectIsNotAvailable() = runComposeUiTest {
        val message = "gfVPN используется правилами маршрутизации. Управляйте общим подключением на главном экране."
        setContent {
            Screen(
                GfVpnV2Settings(manualLinks = links.first()),
                nodes.take(1),
                message = message,
                state = DesktopVpnController.State.VERIFIED,
                operationPending = true,
            )
        }
        onNodeWithText("Отключить gfVPN").assertIsNotEnabled()
        onNodeWithText(message).assertIsDisplayed()
        onNode(isToggleable()).assertIsNotEnabled()
    }

    @Test
    fun activeSessionOffersDisconnectAndLocksEditing() = runComposeUiTest {
        var disconnected = 0
        var state by mutableStateOf(DesktopVpnController.State.VERIFIED)
        setContent {
            Screen(
                GfVpnV2Settings(manualLinks = links[0]),
                nodes.take(1),
                state = state,
                onDisconnect = { disconnected++ },
            )
        }
        onNodeWithText("Подключено; внешний трафик проверен").assertIsDisplayed()
        onNodeWithText("Отключить gfVPN").performClick()
        assertEquals(1, disconnected)
        onNode(isToggleable()).assertIsNotEnabled()
        onNodeWithText("Проверить задержку").performScrollTo().assertIsNotEnabled()
        state = DesktopVpnController.State.STARTING
        waitForIdle()
        onAllNodesWithText("Подключение…").assertCountEquals(2)
        state = DesktopVpnController.State.FAILED
        waitForIdle()
        onNodeWithText("Ошибка соединения").assertIsDisplayed()
        onNodeWithText("Подключить gfVPN").assertDoesNotExist()
        onNodeWithText("Завершить отключение").assertIsEnabled().performClick()
        assertEquals(2, disconnected)
        state = DesktopVpnController.State.STOPPED
        waitForIdle()
        onNodeWithText("Подключить gfVPN").assertIsEnabled()
        onNode(isToggleable()).assertIsEnabled()
    }

    @Test
    fun unavailableRuntimeAllowsConfigurationAndDisablingOldAutoChoiceButNotConnect() = runComposeUiTest {
        var auto by mutableStateOf(true)
        var connected = 0
        setContent {
            Screen(
                GfVpnV2Settings(manualLinks = links[0]), nodes.take(1),
                autoEnabled = auto,
                runtimeSupported = false,
                onAutoEnabled = { auto = it },
                onConnect = { connected++ },
            )
        }
        onNodeWithText("gfVPN v2 на ПК пока доступен только в Linux x64 (.deb)").assertIsDisplayed()
        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
        onNode(isToggleable()).assertIsEnabled().performClick()
        onNode(isToggleable()).assertIsNotEnabled()
        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "auto").assertIsEnabled()
        assertEquals(0, connected)
    }

    @Test
    fun autoSwitchReportsToggleAndBusyStateBlocksActions() = runComposeUiTest {
        val toggles = mutableListOf<Boolean>()
        var busy by mutableStateOf(false)
        setContent {
            Screen(
                GfVpnV2Settings(manualLinks = links[0]),
                nodes.take(1),
                autoEnabled = true,
                busy = busy,
                onAutoEnabled = { toggles += it },
            )
        }
        onNode(isToggleable()).performClick()
        assertEquals(listOf(false), toggles)
        busy = true
        waitForIdle()
        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
        onNode(isToggleable()).assertIsNotEnabled()
    }

    @Test
    fun backendAndKeyOnlyEditsRequireSavingAndPendingOperationsLockRefresh() = runComposeUiTest {
        val events = mutableListOf<String>()
        var settings by mutableStateOf(GfVpnV2Settings(manualLinks = links.first()))
        var pending by mutableStateOf(false)
        setContent {
            Screen(
                settings,
                nodes.take(1),
                operationPending = pending,
                onSave = {
                    settings = it
                    events += "save"
                },
                onRefresh = { events += "refresh" },
                onConnect = { events += "connect" },
            )
        }
        onNodeWithText("Обновить подписки").assertIsNotEnabled()
        val spec = "https://api.example/get_config;front.example;"
        setText("Источник get_config: url;front;pubkey (необязательно)", spec)
        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
        onNodeWithText("Сохранить").performScrollTo().assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(spec, settings.backendSpec)
        onNodeWithText("Обновить подписки").performScrollTo().assertIsEnabled().performClick()

        setText("Ключ доступа к get_config (необязательно)", " demo-key ")
        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
        onNodeWithText("Обновить подписки").assertIsNotEnabled()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        assertEquals("demo-key", settings.backendApiKey)
        pending = true
        waitForIdle()
        onNodeWithText("Подключить gfVPN").assertIsNotEnabled()
        onNodeWithText("Обновить подписки").assertIsNotEnabled()
        onNode(isToggleable()).assertIsNotEnabled()
        pending = false
        waitForIdle()
        onNodeWithText("Подключить gfVPN").performScrollTo().assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(listOf("save", "refresh", "save", "connect"), events)
    }

    private fun androidx.compose.ui.test.ComposeUiTest.setText(label: String, value: String) {
        onNode(hasSetTextAction() and hasText(label)).performScrollTo()
            .performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(value)) }
    }

    @Suppress("LongParameterList")
    @androidx.compose.runtime.Composable
    private fun Screen(
        settings: GfVpnV2Settings,
        nodes: List<ru.ozero.desktop.engines.gfvpn.GfVpnNode>,
        latencies: Map<String, Long?> = emptyMap(),
        autoEnabled: Boolean = false,
        message: String? = null,
        error: String? = null,
        busy: Boolean = false,
        operationPending: Boolean = false,
        state: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        runtimeSupported: Boolean = true,
        autoRefreshPending: Boolean = false,
        onSave: (GfVpnV2Settings) -> Unit = {},
        onRefresh: () -> Unit = {},
        onMeasure: () -> Unit = {},
        onSelect: (String) -> Unit = {},
        onAutoEnabled: (Boolean) -> Unit = {},
        onConnect: () -> Unit = {},
        onDisconnect: () -> Unit = {},
    ) {
        OzeroDesktopTheme {
            Box(Modifier.size(700.dp, 1100.dp)) {
                DesktopGfVpnSettingsScreen(
                    settings = settings,
                    nodes = nodes,
                    latencies = latencies,
                    autoEnabled = autoEnabled,
                    message = if (autoRefreshPending) "Подписки обновляются в фоне." else message,
                    error = error,
                    busy = busy,
                    state = state,
                    operationPending = operationPending,
                    runtimeSupported = runtimeSupported,
                    actions = DesktopGfVpnActions(
                        onSave = onSave,
                        onRefresh = onRefresh.takeUnless { autoRefreshPending },
                        onMeasure = onMeasure,
                        onSelect = onSelect,
                        onAutoEnabled = onAutoEnabled,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                    ),
                )
            }
        }
    }
}
