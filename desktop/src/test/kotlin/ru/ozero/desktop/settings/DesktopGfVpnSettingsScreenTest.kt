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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.gfVpnCountryItems
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.core.DesktopVpnController
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class DesktopGfVpnSettingsScreenTest {
    private val links = listOf(
        "trojan://pw@de.example:443#🇩🇪 Berlin",
        "hy2://pw@nl.example:443#🇳🇱 Amsterdam",
        "trojan://pw@x.example:443#Plain",
    )
    private val nodes = GfVpnShareLinks.parseAll(links.joinToString(separator = "\n"))

    @Test
    fun countryPresentationKeepsKeysAndSortsRussiaBeforeGroupSize() {
        val countries = gfVpnCountryItems(
            listOf(
                "DE" to listOf("de-1" to "A", "de-2" to "B", "de-3" to "C"),
                "RU" to listOf("ru-1" to "D"),
                "NL" to listOf("nl-1" to "E", "nl-2" to "F"),
            ),
            Locale.forLanguageTag("ru"),
        )
        assertEquals(listOf("RU", "DE", "NL"), countries.map { it.code })
        assertEquals("🇷🇺", countries.first().flag)
        assertEquals("Россия", countries.first().name)
        assertEquals(listOf("ru-1" to "D"), countries.first().choices)
    }

    @Test
    fun onlyOwnedEarlyStartOffersCancellation() {
        val waiting = desktopGfVpnPresentation(DesktopVpnController.State.STARTING, "en")
        val owned = desktopGfVpnPresentation(DesktopVpnController.State.STARTING, "en", canCancelStart = true)
        assertNull(waiting.connectAction)
        assertEquals(false, owned.connectAction)
        assertEquals("Cancel", owned.label)
    }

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
    fun splitTunnelControlFollowsConnectionState() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        var opened = 0
        setContent { Screen(GfVpnV2Settings(), emptyList(), state = state, onOpenSplitTunnel = { opened++ }) }
        gfVpnText("Раздельное туннелирование").assertIsEnabled().performClick()
        assertEquals(1, opened)
        runOnIdle { state = DesktopVpnController.State.STARTING }
        gfVpnText("Раздельное туннелирование").assertIsNotEnabled()
    }

    @Test
    fun ownedPreparationCanBeCancelledWhileSourcesStayLocked() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STARTING)
        var pending by mutableStateOf(true)
        var cancellable by mutableStateOf(true)
        var error by mutableStateOf<String?>(null)
        var cancellations = 0
        var refreshes = 0
        setContent {
            Screen(
                GfVpnV2Settings(subscriptionUrls = listOf("https://example.test/sub")),
                emptyList(),
                state = state,
                operationPending = pending,
                canCancelStart = cancellable,
                error = error,
                onRefresh = { refreshes++ },
                onDisconnect = {
                    cancellations++
                    state = DesktopVpnController.State.STOPPING
                    cancellable = false
                },
            )
        }
        gfVpnText("Раздельное туннелирование").assertIsNotEnabled()
        gfVpnNodeTag("gfvpn-load-public-source").assertIsNotEnabled()
        gfVpnText("Обновить подписки").assertIsNotEnabled()
        gfVpnText("Отмена").assertIsEnabled().performClick()
        assertEquals(1, cancellations)
        gfVpnNode(hasText("Отключение…") and hasClickAction()).assertIsNotEnabled()
        assertEquals(0, refreshes)

        runOnIdle {
            state = DesktopVpnController.State.FAILED
            pending = false
            error = "Ошибка подготовки"
        }
        gfVpnText("Ошибка подготовки").assertIsDisplayed()
        gfVpnText("Раздельное туннелирование").assertIsNotEnabled()
        runOnIdle {
            state = DesktopVpnController.State.STOPPED
            error = null
        }
        gfVpnText("Раздельное туннелирование").assertIsEnabled()
        gfVpnNodeTag("gfvpn-load-public-source").assertIsEnabled()
        gfVpnText("Обновить подписки").assertIsEnabled()
    }

    @Test
    fun emptyCatalogExplainsSetupAndDisablesConnectAndRefresh() = runComposeUiTest {
        var catalogueRequests = 0
        setContent {
            Screen(GfVpnV2Settings(), emptyList(), onLoadCyberportalPacks = { catalogueRequests++ })
        }
        onAllNodesWithText("gfVPN").assertCountEquals(1)
        gfVpnText("Добавьте ссылку на сервер или подписку.").assertIsDisplayed()
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnText("Обновить подписки").assertIsNotEnabled()
        gfVpnText("Сохранить").assertIsNotEnabled()
        gfVpnNodeTag("gfvpn-load-cyberportal-catalog").performClick()
        onNodeWithText("При загрузке каталога Cyberportal увидит ваш IP", substring = true).assertIsDisplayed()
        onNodeWithText("Все сохранённые подписки", substring = true).assertIsDisplayed()
        assertEquals(0, catalogueRequests)
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        assertEquals(1, catalogueRequests)
    }

    @Test
    fun publicSubscriptionClickSavesThenRefreshesOnlyTheOptedInSource() = runComposeUiTest {
        var settings by mutableStateOf(GfVpnV2Settings())
        val refreshes = mutableListOf<GfVpnV2Settings>()
        setContent {
            Screen(settings, emptyList(), onSave = { settings = it }, onRefresh = { refreshes += settings })
        }
        gfVpnText("Бесплатный список Pawdroid", substring = true).assertIsDisplayed()
        assertTrue(refreshes.isEmpty())
        gfVpnNodeTag("gfvpn-load-public-source").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(listOf(GfVpnPublicSource.URL), settings.subscriptionUrls)
        assertEquals(listOf(settings), refreshes)
        assertEquals("", settings.backendSpec)
    }

    @Test
    fun failedPublicSourceSaveDoesNotStartARequest() = runComposeUiTest {
        var error by mutableStateOf<String?>(null)
        var refreshes = 0
        setContent {
            Screen(
                GfVpnV2Settings(), emptyList(), error = error,
                onSave = { error = "Не удалось сохранить настройки gfVPN." }, onRefresh = { refreshes++ }
            )
        }
        gfVpnNodeTag("gfvpn-load-public-source").performClick()
        waitForIdle()
        assertEquals(0, refreshes)
        gfVpnText("Не удалось сохранить настройки gfVPN.").assertIsDisplayed()
    }

    @Test
    fun publicSubscriptionRequiresConsentForEveryMixedRefreshAndPreservesSavedSources() = runComposeUiTest {
        val pack = "https://warp-gen.cyb-portal.org/CP-002"
        val initial = GfVpnV2Settings(
            manualLinks = links.first(),
            subscriptionUrls = listOf("https://private.example/sub", pack),
            backendSpec = "https://backend.example",
            backendApiKey = "fixture-key",
            selection = nodes.last().key,
            cachedLinks = listOf(GfVpnCachedLink(links[1], "sub:$pack"), GfVpnCachedLink(links.last(), "backend")),
            lastRefreshMs = 123L,
            lastRefreshIncomplete = true,
        )
        val stale = GfVpnCachedLink(links.first(), GfVpnPublicSource.CACHE_SOURCE)
        var settings by mutableStateOf(initial.copy(cachedLinks = initial.cachedLinks + stale))
        val saves = mutableListOf<GfVpnV2Settings>()
        val refreshes = mutableListOf<GfVpnV2Settings>()
        setContent {
            Screen(
                settings, nodes,
                onSave = { saves += it },
                onRefresh = { refreshes += settings },
            )
        }
        gfVpnNodeTag("gfvpn-load-public-source").assertIsEnabled().performClick()
        onNodeWithText("Обновятся все подписки", substring = true).assertIsDisplayed()
        onNodeWithText("GitHub и другие источники увидят ваш IP", substring = true).assertIsDisplayed()
        onNodeWithTag("gfvpn-public-refresh-cancel").performClick()
        waitForIdle()
        assertTrue(saves.isEmpty())
        assertTrue(refreshes.isEmpty())

        gfVpnNodeTag("gfvpn-load-public-source").performClick()
        onNodeWithTag("gfvpn-public-refresh-confirm").performClick()
        waitForIdle()
        val expected = initial.copy(subscriptionUrls = initial.subscriptionUrls + GfVpnPublicSource.URL)
        assertEquals(listOf(expected), saves)
        assertTrue(refreshes.isEmpty())
        gfVpnNodeTag("gfvpn-load-public-source").assertIsNotEnabled()
        settings = saves.single()
        waitForIdle()
        assertEquals(listOf(expected), refreshes)

        gfVpnNodeTag("gfvpn-load-public-source").performClick()
        onNodeWithTag("gfvpn-public-refresh-confirm").assertIsDisplayed()
        assertEquals(listOf(expected), refreshes)
        onNodeWithTag("gfvpn-public-refresh-confirm").performClick()
        waitForIdle()
        assertEquals(listOf(expected), saves)
        assertEquals(listOf(expected, expected), refreshes)
    }

    @Test
    fun cyberportalCatalogueRequiresExplicitConsentAndPackSelectionSavesSourceBeforeRefresh() = runComposeUiTest {
        val pack = GfVpnCyberportalPack("CP-002", "TLS pack", "https://warp-gen.cyb-portal.org/CP-002")
        var settings by mutableStateOf(GfVpnV2Settings())
        var packs by mutableStateOf(emptyList<GfVpnCyberportalPack>())
        var loading by mutableStateOf(false)
        var catalogueRequests = 0
        val saved = mutableListOf<GfVpnV2Settings>()
        val refreshed = mutableListOf<GfVpnV2Settings>()
        setContent {
            Screen(
                settings,
                emptyList(),
                cyberportalPacks = packs,
                cyberportalLoading = loading,
                onLoadCyberportalPacks = {
                    catalogueRequests++
                    loading = true
                },
                onSave = {
                    saved += it
                    settings = it
                },
                onRefresh = { refreshed += settings },
            )
        }
        gfVpnNodeTag("gfvpn-load-cyberportal-catalog").performClick()
        onNodeWithText("При загрузке каталога Cyberportal увидит ваш IP.", substring = true).assertIsDisplayed()
        assertEquals(0, catalogueRequests)
        onNodeWithTag("gfvpn-cyberportal-consent-cancel").performClick()
        assertEquals(0, catalogueRequests)

        gfVpnNodeTag("gfvpn-load-cyberportal-catalog").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        assertEquals(1, catalogueRequests)
        waitForIdle()
        loading = false
        packs = listOf(pack)
        waitForIdle()
        onNodeWithTag(DESKTOP_GFVPN_CYBERPORTAL_PACK_TEST_TAG_PREFIX + pack.id).performClick()
        waitForIdle()
        assertEquals(listOf(pack.url), settings.subscriptionUrls)
        assertEquals(listOf(settings), saved)
        assertEquals(listOf(settings), refreshed)
        // The subscriptions editor now directly follows the two source cards.
        onAllNodes(hasText(pack.url) and !hasSetTextAction()).assertCountEquals(0)
        gfVpnNode(hasSetTextAction() and hasText(pack.url)).assertIsDisplayed()
        onAllNodesWithText(pack.url).assertCountEquals(1)
    }

    @Test
    fun savedSubscriptionCanConnectBeforeItsFirstRefreshButInvalidSourceCannot() = runComposeUiTest {
        val source = GfVpnV2Settings(subscriptionUrls = listOf("https://fixture.example.invalid/sub"))
        var settings by mutableStateOf(source)
        var connected = 0
        setContent {
            Screen(settings, emptyList(), onConnect = { connected++ })
        }
        gfVpnText("Подключить gfVPN").assertIsEnabled().performClick()
        assertEquals(1, connected)
        gfVpnText("Подключитесь или обновите подписки, чтобы загрузить серверы.").assertIsDisplayed()
        settings = GfVpnV2Settings(subscriptionUrls = listOf("invalid"))
        waitForIdle()
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnText("Добавьте ссылку на сервер или подписку.").assertIsDisplayed()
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
        gfVpnText("Подключить gfVPN").assertIsEnabled().performClick()
        gfVpnText("Обновить подписки").assertIsNotEnabled()
        assertEquals(listOf("connect"), requests)
        gfVpnText("Подписки обновляются в фоне.").assertIsDisplayed()
    }

    @Test
    fun serverListSelectsAutoCountryOrNodeAndMeasuresLatency() = runComposeUiTest {
        val selected = mutableListOf<String>()
        var selection by mutableStateOf("auto")
        var measured = 0
        var connected = 0
        setContent {
            Screen(
                GfVpnV2Settings(manualLinks = links.joinToString(separator = "\n"), selection = selection),
                nodes,
                latencies = mapOf(nodes[0].key to 12L),
                message = "Готово",
                error = "Сбой источника",
                onSelect = {
                    selected += it
                    selection = it
                },
                onMeasure = { measured++ },
                onConnect = { connected++ },
            )
        }
        gfVpnNodeTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "auto").assertIsSelected()
        gfVpnText("🇩🇪 Германия — серверов: 1").assertIsDisplayed()
        gfVpnText("🇳🇱 Нидерланды — серверов: 1").assertIsDisplayed()
        gfVpnNodeTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "country:DE").performClick()
        gfVpnText("Любой сервер группы").performClick()
        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + nodes[0].key).assertIsDisplayed().performClick()
        gfVpnText("🇩🇪 Berlin · trojan · 12 мс", substring = true).assertIsDisplayed().performClick()
        onNodeWithText("Любой сервер группы").assertIsDisplayed().performClick()
        gfVpnNodeTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "country:NL").performClick()
        gfVpnNodeTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + nodes[2].key).performClick()
        assertEquals(listOf("country:DE", nodes[0].key, "country:DE", "country:NL", nodes[2].key), selected)
        gfVpnText("Проверить задержку").performClick()
        assertEquals(1, measured)
        gfVpnText("Подключить gfVPN").performClick()
        assertEquals(1, connected)
        gfVpnText("Готово").assertIsDisplayed()
        gfVpnText("Сбой источника").assertIsDisplayed()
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
        gfVpnText("Обновить подписки").assertIsEnabled().performClick()
        assertEquals(1, refreshed)
        setText("Адреса подписок (по одному на строку)", " https://sub.example/a \n\n https://sub.example/b ")
        setText(
            "Источник get_config: url;front;pubkey (необязательно)",
            " https://api.example/get_config;front.example; ",
        )
        setText("Ключ доступа к get_config (необязательно)", " secret ")
        setText("Ссылки серверов (по одной на строку)", " " + links[1] + " ")
        gfVpnText("Сохраните изменения перед подключением.").assertIsDisplayed()
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnText("Обновить подписки").assertIsNotEnabled()
        gfVpnText("Сохранить").assertIsEnabled().performClick()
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
        gfVpnText("Сохранить").assertIsNotEnabled()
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
        gfVpnText("Отключить gfVPN").assertIsNotEnabled()
        gfVpnText(message).assertIsDisplayed()
        gfVpnNode(isToggleable()).assertIsNotEnabled()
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
        gfVpnText("Подключено; внешний трафик проверен").assertIsDisplayed()
        gfVpnText("Отключить gfVPN").performClick()
        assertEquals(1, disconnected)
        gfVpnNode(isToggleable()).assertIsNotEnabled()
        gfVpnText("Проверить задержку").assertIsNotEnabled()
        state = DesktopVpnController.State.STARTING
        waitForIdle()
        gfVpnNode(hasText("Подключение…"))
        onAllNodesWithText("Подключение…").assertCountEquals(2)
        state = DesktopVpnController.State.FAILED
        waitForIdle()
        gfVpnText("Ошибка соединения").assertIsDisplayed()
        onNodeWithText("Подключить gfVPN").assertDoesNotExist()
        gfVpnText("Завершить отключение").assertIsEnabled().performClick()
        assertEquals(2, disconnected)
        state = DesktopVpnController.State.STOPPED
        waitForIdle()
        gfVpnText("Подключить gfVPN").assertIsEnabled()
        gfVpnNode(isToggleable()).assertIsEnabled()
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
        gfVpnText("gfVPN v2 на ПК пока доступен только в Linux x64 / Windows x64").assertIsDisplayed()
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnNode(isToggleable()).assertIsEnabled().performClick()
        gfVpnNode(isToggleable()).assertIsNotEnabled()
        gfVpnNodeTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "auto").assertIsEnabled()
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
        gfVpnNode(isToggleable()).performClick()
        assertEquals(listOf(false), toggles)
        busy = true
        waitForIdle()
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnNode(isToggleable()).assertIsNotEnabled()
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
        gfVpnText("Обновить подписки").assertIsNotEnabled()
        val spec = "https://api.example/get_config;front.example;"
        setText("Источник get_config: url;front;pubkey (необязательно)", spec)
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnText("Сохранить").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(spec, settings.backendSpec)
        gfVpnText("Обновить подписки").assertIsEnabled().performClick()

        setText("Ключ доступа к get_config (необязательно)", " demo-key ")
        gfVpnNodeTag("gfvpn-load-public-source").assertIsNotEnabled()
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnText("Обновить подписки").assertIsNotEnabled()
        gfVpnText("Сохранить").performClick()
        waitForIdle()
        assertEquals("demo-key", settings.backendApiKey)
        pending = true
        waitForIdle()
        gfVpnText("Подключить gfVPN").assertIsNotEnabled()
        gfVpnText("Обновить подписки").assertIsNotEnabled()
        gfVpnNode(isToggleable()).assertIsNotEnabled()
        pending = false
        waitForIdle()
        gfVpnText("Подключить gfVPN").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(listOf("save", "refresh", "save", "connect"), events)
    }

    @Test
    fun maximumCatalogComposesOnlyVisibleRowsAndCanSelectItsLastNode() = runComposeUiTest {
        val full = GfVpnShareLinks.parseAll(
            (1..GfVpnShareLinks.MAX_NODES).joinToString("\n") {
                "trojan://pw@node$it.example:443#Node$it"
            }
        )
        var selection by mutableStateOf("auto")
        var error by mutableStateOf<String?>(null)
        setContent {
            Screen(
                GfVpnV2Settings(selection = selection, subscriptionUrls = listOf("https://source.example/catalog")),
                full, error = error, onSelect = { selection = it }, onRefresh = { error = "Refresh failed" },
            )
        }
        val rows = SemanticsMatcher("gfVPN option rows") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX) == true
        }
        assertTrue(onAllNodes(rows).fetchSemanticsNodes().size < 50)
        val lastTag = DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + full.last().key
        onNodeWithTag(lastTag).assertDoesNotExist()
        gfVpnNodeTag("gfvpn-go-to-sources").performClick()
        onNodeWithTag("gfvpn-load-cyberportal-catalog").assertIsDisplayed()
        onNodeWithTag("gfvpn-load-public-source").assertIsDisplayed()
        onNodeWithTag("gfvpn-back-to-modes").assertIsDisplayed().performClick()
        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "auto").assertIsDisplayed().assertIsSelected()
        onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("node:" + full.last().key)
        onNodeWithTag(lastTag).assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(full.last().key, selection)
        onNodeWithTag(lastTag).assertIsSelected()
        assertTrue(onAllNodes(rows).fetchSemanticsNodes().size < 50)
        onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("source-actions")
        gfVpnText("Сохранить").assertIsNotEnabled()
        gfVpnText("Обновить подписки").assertIsEnabled().performClick()
        waitForIdle()
        // A source failure must be immediately visible at the controls, not
        // 1024 rows away at the connection status.
        onNodeWithText("Refresh failed").assertIsDisplayed()
    }

    @Test
    fun unrecognizedCountryDoesNotHideItsRealNode() = runComposeUiTest {
        val node = nodes[2].copy(countryCode = "ZZ")
        var selection by mutableStateOf("auto")
        setContent { Screen(GfVpnV2Settings(selection = selection), listOf(node), onSelect = { selection = it }) }
        onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "country:ZZ").assertDoesNotExist()
        gfVpnNodeTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + node.key).performClick()
        assertEquals(node.key, selection)
    }

    @Test
    fun largeCountryKeepsNodesLazyAndSelectable() = runComposeUiTest {
        val full = GfVpnShareLinks.parseAll(
            (1..100).joinToString("\n") { "trojan://pw@node$it.example:443#🇩🇪 Node$it" },
        )
        var selection by mutableStateOf("country:DE")
        setContent {
            Screen(
                GfVpnV2Settings(selection = selection),
                full,
                onSelect = { selection = it },
            )
        }
        val last = full.last()
        val lastTag = DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + last.key
        onNodeWithTag(lastTag).assertDoesNotExist()
        onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("node:" + last.key)
        onNodeWithTag(lastTag).assertIsDisplayed().performClick()
        assertEquals(last.key, selection)
        onNodeWithTag(lastTag).assertIsSelected()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.setText(label: String, value: String) {
        gfVpnNode(hasSetTextAction() and hasText(label))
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
        canCancelStart: Boolean = false,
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
        cyberportalPacks: List<GfVpnCyberportalPack> = emptyList(),
        cyberportalLoading: Boolean = false,
        onLoadCyberportalPacks: (() -> Unit)? = null,
        onOpenSplitTunnel: () -> Unit = {},
    ) {
        OzeroDesktopTheme {
            Box(Modifier.size(700.dp, 1100.dp)) {
                DesktopGfVpnSettingsScreen(
                    settings = settings,
                    nodes = nodes,
                    latencies = latencies,
                    autoEnabled = autoEnabled,
                    feedback = DesktopGfVpnScreenFeedback(
                        message = if (autoRefreshPending) "Подписки обновляются в фоне." else message,
                        error = error,
                        busy = busy,
                        operationPending = operationPending,
                        canCancelStart = canCancelStart,
                    ),
                    state = state,
                    runtimeSupported = runtimeSupported,
                    cyberportalCatalog = DesktopGfVpnCatalogState(cyberportalPacks, cyberportalLoading),
                    actions = DesktopGfVpnActions(
                        onSave = onSave,
                        onRefresh = onRefresh.takeUnless { autoRefreshPending },
                        onMeasure = onMeasure,
                        onSelect = onSelect,
                        onAutoEnabled = onAutoEnabled,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                        onOpenSplitTunnel = onOpenSplitTunnel,
                        onLoadCyberportalPacks = onLoadCyberportalPacks,
                    ),
                )
            }
        }
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.gfVpnNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
    onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).performScrollToNode(matcher)
    return onNode(matcher)
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.gfVpnText(text: String, substring: Boolean = false): SemanticsNodeInteraction =
    gfVpnNode(hasText(text, substring = substring))

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.gfVpnNodeTag(tag: String): SemanticsNodeInteraction = gfVpnNode(hasTestTag(tag))
