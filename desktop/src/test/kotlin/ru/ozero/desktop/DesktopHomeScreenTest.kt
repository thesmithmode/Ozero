package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_GROUP_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnActions
import ru.ozero.desktop.settings.DesktopGfVpnCatalogState
import ru.ozero.desktop.settings.DesktopGfVpnSettingsScreen
import ru.ozero.desktop.settings.startGfVpnPacks
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
@Suppress("LargeClass")
class DesktopHomeScreenTest {
    private var unconfiguredEngineFixture = UnconfiguredEngineFixture()
    private val access = mutableStateOf(DesktopHomeAccess.Standard)

    private data class WarpTrafficFixture(
        val peerHandshakeConfirmed: Boolean = false,
        val receivedBytes: Long? = null,
        val sentBytes: Long? = null,
    )

    private data class UnconfiguredEngineFixture(
        val supported: Boolean = false,
        val selectionAccepted: Boolean = true,
    )

    private data class GfVpnHomeFixture(
        val supported: Boolean = true,
        val onBrowse: (() -> Unit)? = null,
        val onQuickStart: (suspend () -> Unit)? = null,
    )

    @Test
    fun `Auto falling back to standalone ByeDPI announces local mode and stops the local engine`() = runComposeUiTest {
        access.value = DesktopHomeAccess.Local
        val actions = mutableListOf<String>()
        setContent {
            home(
                compact = true,
                otherSessionLabel = "ByeDPI",
                otherSessionState = DesktopVpnController.State.VERIFIED,
                otherSessionActive = true,
                onDisconnectOther = { actions += "stop" },
            )
        }
        onNodeWithText("Локальный режим").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertTextEquals("ByeDPI")
        onNodeWithText("Подключено").assertDoesNotExist()
        onNodeWithContentDescription("Отключить VPN").assertDoesNotExist()
        onNodeWithContentDescription("Остановить ByeDPI").assertIsEnabled().performClick()
        assertEquals(listOf("stop"), actions)
    }

    @Test
    fun `compact expert home keeps power and engine controls visible from the top`() = runComposeUiTest {
        setContent { home(compact = true) }
        onNodeWithText("Отключено").assertTopPositionInRootIsEqualTo(8.dp)
        onNodeWithTag("power_disc").assertTopPositionInRootIsEqualTo(48.dp)
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).assertIsDisplayed()
    }

    @Test
    fun `idle expert home keeps the full disc and zero chart but unavailable live counters stay explicit`() =
        runComposeUiTest {
            val state = mutableStateOf(DesktopVpnController.State.STOPPED)
            setContent {
                Column(Modifier.size(340.dp, 640.dp)) {
                    Box(Modifier.weight(1f)) {
                        home(state = state.value, compact = true)
                    }
                    OzeroDesktopTheme { DesktopDock(DesktopTab.Home) {} }
                }
            }
            val button = onNodeWithContentDescription("Подключить VPN").getUnclippedBoundsInRoot()
            assertTrue(button.bottom - button.top >= 160.dp)
            onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertIsDisplayed()
            onNodeWithTag("desktop_traffic_periods").assertIsDisplayed()
            val scrollbar = onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).getUnclippedBoundsInRoot()
            assertTrue(scrollbar.bottom <= onNodeWithTag("bottom_dock").getUnclippedBoundsInRoot().top)
            state.value = DesktopVpnController.State.VERIFIED
            onNodeWithText("Счётчики трафика недоступны").assertIsDisplayed()
            onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertDoesNotExist()
        }

    @Test
    fun `starting and failed home keep chart controls without presenting idle counters`() = runComposeUiTest {
        val state = mutableStateOf(DesktopVpnController.State.STARTING)
        setContent { home(state = state.value, compact = true) }
        onNodeWithTag("desktop_traffic_chart").assertExists()
        onNodeWithTag("desktop_traffic_periods").assertExists()
        onNodeWithText("Счётчики трафика недоступны").assertExists()
        onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertDoesNotExist()
        runOnIdle {
            state.value = DesktopVpnController.State.STOPPED
            access.value = DesktopHomeAccess.Failed
        }
        onNodeWithTag("desktop_traffic_chart").assertExists()
        onNodeWithTag("desktop_traffic_periods").assertExists()
        onNodeWithText("Счётчики трафика недоступны").assertExists()
        onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertDoesNotExist()
    }

    @Test
    fun `compact connected home scrolls controls while keeping the dock accessible`() = runComposeUiTest {
        setContent { homeWithIpMetadata(DesktopConnectionIpMetadata("singbox", null), compactWindow = true) }
        val power = onNodeWithContentDescription("Отключить VPN").assertIsDisplayed().getUnclippedBoundsInRoot()
        val dock = onNodeWithTag("bottom_dock").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(power.bottom - power.top >= 160.dp)
        assertTrue(dock.bottom <= 640.dp)
        onNodeWithText("Выходной узел").performScrollTo().assertIsDisplayed()
        onNodeWithTag("desktop_traffic_chart").performScrollTo().assertIsDisplayed()
        for (text in listOf("↓ 1.0 MB", "↑ 2.0 KB")) {
            onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_GROUP_TEST_TAG).performScrollTo().assertIsDisplayed()
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).assertIsDisplayed()
        onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).assertIsDisplayed()
        val engines = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).getUnclippedBoundsInRoot()
        val scrollbar = onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).getUnclippedBoundsInRoot()
        assertTrue(engines.bottom <= scrollbar.top, "Engine row $engines overlaps scrollbar $scrollbar")
        assertTrue(scrollbar.bottom <= dock.top, "Scrollbar $scrollbar overlaps dock $dock")
        onNodeWithTag("bottom_dock").assertIsDisplayed()
    }

    @Test
    fun `compact home keeps idle controls in order`() = runComposeUiTest {
        setContent { home(compact = true) }
        val state = onNodeWithText("Отключено").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val power = onNodeWithContentDescription("Подключить VPN").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).assertIsDisplayed()
        assertTrue(state.bottom <= power.top)
    }

    @Test
    fun `IP metadata failure is shown without a claim about tunnel traffic`() = runComposeUiTest {
        setContent {
            homeWithIpMetadata(DesktopConnectionIpMetadata("singbox", null))
        }

        onNodeWithText("SINGBOX").assertIsDisplayed()
        onNodeWithText("Не удалось получить IP: IP не определён").assertExists()
        onNodeWithText("Выходной узел").assertExists()
    }

    @Test
    fun `IP metadata success shows address flag and location`() = runComposeUiTest {
        setContent {
            homeWithIpMetadata(
                DesktopConnectionIpMetadata(
                    engineId = "singbox",
                    info = DesktopIpInfo(
                        ip = "203.0.113.8",
                        country = "Example Country",
                        countryCode = "US",
                        city = "Example City",
                    ),
                ),
            )
        }

        val power = onNodeWithTag("power_disc").fetchSemanticsNode().boundsInRoot
        val ipTitle = onNodeWithText("Выходной узел").fetchSemanticsNode().boundsInRoot
        assertTrue(ipTitle.top >= power.bottom)
        onNodeWithText("203.0.113.8").assertIsDisplayed()
        onNodeWithText("🇺🇸").assertIsDisplayed()
        onNodeWithText("Example City, Example Country").assertIsDisplayed()
        onAllNodesWithText("IP не определён").assertCountEquals(0)
    }

    @Test
    fun `invalid country code uses white flag and unknown location is shown`() = runComposeUiTest {
        setContent {
            homeWithIpMetadata(
                DesktopConnectionIpMetadata(
                    engineId = "singbox",
                    info = DesktopIpInfo(
                        ip = "198.51.100.9",
                        country = null,
                        countryCode = "a1",
                        city = null,
                    ),
                ),
            )
        }

        onNodeWithText("198.51.100.9").assertIsDisplayed()
        onNodeWithText("🏳").assertIsDisplayed()
        onNodeWithText("Страна неизвестна").assertIsDisplayed()
        onNodeWithText("Выходной узел").assertIsDisplayed()
        onAllNodesWithText("null").assertCountEquals(0)
    }

    @Test
    fun `available idle home connects and unavailable engine disables the power control`() = runComposeUiTest {
        val selectedEngineAvailable = mutableStateOf(false)
        var connectCount = 0
        setContent {
            home(
                selectedEngineAvailable = selectedEngineAvailable.value,
                onConnect = { connectCount++ },
            )
        }

        onNodeWithContentDescription("Подключить VPN").assertIsNotEnabled()
        selectedEngineAvailable.value = true
        onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()

        assertEquals(1, connectCount)
    }

    @Test
    fun `empty gfVPN opens catalogue only after explicit consent`() = runComposeUiTest {
        var loads = 0
        setContent {
            home(
                manualEngineId = DesktopEngineOption.GFVPN.name,
                selectedEngineAvailable = false,
                gfVpn = GfVpnHomeFixture(onBrowse = { loads++ }),
                onConnect = { error("Browsing must not start a tunnel") },
            )
        }
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-cancel").performClick()
        assertEquals(0, loads)
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        waitForIdle()
        assertEquals(1, loads)
    }

    @Test
    fun `home quick consent starts only after a click and loading remains cancellable`() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        var finished = 0
        var cancelled = 0
        setContent {
            home(
                manualEngineId = DesktopEngineOption.GFVPN.name,
                gfVpn = GfVpnHomeFixture(
                    onBrowse = { error("Catalogue browsing is a separate action") },
                    onQuickStart = {
                        loads++
                        try {
                            gate.await()
                            finished++
                        } finally {
                            cancelled++
                        }
                    },
                ),
            )
        }
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithText("сохранит и обновит их подписки", substring = true).assertIsDisplayed()
        onNodeWithTag("gfvpn-cyberportal-consent-body")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy))
        assertEquals(0, loads)
        onNodeWithTag("gfvpn-cyberportal-consent-quick-start").performClick()
        onNodeWithText("Загрузка каталога…").assertIsDisplayed()
        onNodeWithTag("gfvpn-cyberportal-consent-quick-start").assertIsNotEnabled()
        onNodeWithTag("gfvpn-cyberportal-consent-cancel").performClick()
        waitForIdle()
        gate.complete(Unit)
        waitForIdle()
        assertEquals(1, loads)
        assertEquals(1, cancelled)
        assertEquals(0, finished)
    }

    @Test
    fun `english home consent describes the quick start and keeps catalogue browsing`() = runComposeUiTest {
        var starts = 0
        var browses = 0
        setContent {
            home(
                manualEngineId = DesktopEngineOption.GFVPN.name,
                languageTag = "en",
                gfVpn = GfVpnHomeFixture(onBrowse = { browses++ }, onQuickStart = { starts++ }),
            )
        }
        onNodeWithTag("home-gfvpn-catalog").performClick()
        onNodeWithText("randomly selects up to three packs", substring = true).assertIsDisplayed()
        onNodeWithText("Load catalogue").assertIsEnabled()
        onNodeWithText("Load and connect").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(1, starts)
        assertEquals(0, browses)
    }

    @Test
    fun `changing engine while gfVPN consent is open dismisses the pending browse`() = runComposeUiTest {
        val selected = mutableStateOf(DesktopEngineOption.GFVPN.name)
        var loads = 0
        var starts = 0
        setContent {
            home(
                manualEngineId = selected.value,
                gfVpn = GfVpnHomeFixture(onBrowse = { loads++ }),
                onConnect = { starts++ },
            )
        }
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").assertExists()
        runOnIdle { selected.value = DesktopEngineOption.WARP.name }
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").assertDoesNotExist()
        onNodeWithContentDescription("Подключить VPN").performClick()
        assertEquals(0, loads)
        assertEquals(1, starts)
    }

    @Test
    fun `home consent leads to explicit gfVPN quick start and connect`() = runComposeUiTest {
        val packs = listOf(GfVpnCyberportalPack("CP-001", "Pack", "https://warp-gen.cyb-portal.org/CP-001"))
        val settings = mutableStateOf(GfVpnV2Settings())
        val published = mutableStateOf(emptyList<GfVpnCyberportalPack>())
        val showingSettings = mutableStateOf(false)
        val events = mutableListOf<String>()
        setContent {
            if (!showingSettings.value) {
                home(
                    manualEngineId = DesktopEngineOption.GFVPN.name,
                    gfVpn = GfVpnHomeFixture(
                        onBrowse = {
                            events += "catalogue"
                            showingSettings.value = true
                            published.value = packs
                        },
                    ),
                    onConnect = { error("Home must request consent before setup") },
                )
            } else {
                OzeroDesktopTheme {
                    DesktopGfVpnSettingsScreen(
                        settings = settings.value,
                        nodes = emptyList(),
                        latencies = emptyMap(),
                        autoEnabled = false,
                        state = DesktopVpnController.State.STOPPED,
                        cyberportalCatalog = DesktopGfVpnCatalogState(published.value),
                        actions = DesktopGfVpnActions(
                            onLoadCyberportalPacks = {},
                            onQuickStart = { chosen ->
                                startGfVpnPacks(
                                    current = settings.value,
                                    published = published.value,
                                    chosen = chosen,
                                    save = {
                                        settings.value = it
                                        events += "save"
                                        true
                                    },
                                    connect = { events += "connect" },
                                )
                            },
                        ),
                    )
                }
            }
        }
        onNodeWithContentDescription("Подключить VPN").performClick()
        assertTrue(events.isEmpty())
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        assertEquals(listOf("catalogue"), events)
        onNodeWithTag("gfvpn-quick-start").performClick()
        assertEquals(listOf("catalogue", "save", "connect"), events)
        assertEquals(listOf(packs.single().url), settings.value.subscriptionUrls)
    }

    @Test
    fun `configured gfVPN starts normally without reopening catalogue consent`() = runComposeUiTest {
        var starts = 0
        setContent {
            home(manualEngineId = DesktopEngineOption.GFVPN.name, onConnect = { starts++ })
        }
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").assertDoesNotExist()
        assertEquals(1, starts)
    }

    @Test
    fun `automatic startup never opens gfVPN catalogue without a user click`() = runComposeUiTest {
        mainClock.autoAdvance = false
        var loads = 0
        var starts = 0
        setContent {
            home(
                manualEngineId = DesktopEngineOption.GFVPN.name,
                selectedEngineAvailable = false,
                autoConnectAtLaunch = true,
                gfVpn = GfVpnHomeFixture(onBrowse = { loads++ }),
                onAutoConnect = { starts++ },
            )
        }
        mainClock.advanceTimeBy(11_000)
        waitForIdle()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").assertDoesNotExist()
        assertEquals(0, loads)
        assertEquals(0, starts)
    }

    @Test
    fun `manual selection can report an unavailable runtime on connect`() = runComposeUiTest {
        var connectCount = 0
        setContent {
            home(
                manualEngineId = DesktopEngineOption.GFVPN.name,
                selectedEngineAvailable = false,
                onConnect = { connectCount++ },
            )
        }

        onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()
        assertEquals(1, connectCount)
    }

    @Test
    fun `compact home disconnects an active other engine from the power control`() = runComposeUiTest {
        var connectCount = 0
        var disconnectOtherCount = 0
        setContent {
            home(
                compact = true,
                otherSessionActive = true,
                otherSessionLabel = "Другой движок",
                otherSessionState = DesktopVpnController.State.VERIFIED,
                onConnect = { connectCount++ },
                onDisconnectOther = { disconnectOtherCount++ },
            )
        }

        onNodeWithText("Другой движок").assertIsDisplayed()
        onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()

        assertEquals(0, connectCount)
        assertEquals(1, disconnectOtherCount)
    }

    @Test
    fun `compact home prioritizes cancel over disconnecting another engine`() = runComposeUiTest {
        var cancelCount = 0
        var disconnectOtherCount = 0
        setContent {
            home(
                compact = true,
                showCancelConnect = true,
                otherSessionActive = true,
                otherSessionLabel = "Другой движок",
                otherSessionState = DesktopVpnController.State.VERIFIED,
                onCancelConnect = { cancelCount++ },
                onDisconnectOther = { disconnectOtherCount++ },
            )
        }

        onNodeWithContentDescription("Отменить подключение").assertIsEnabled().performClick()
        assertEquals(1, cancelCount)
        assertEquals(0, disconnectOtherCount)
    }

    @Test
    fun `compact home disables power while another engine operation is pending`() = runComposeUiTest {
        setContent {
            home(
                compact = true,
                otherSessionActive = true,
                otherSessionLabel = "Другой движок",
                otherSessionState = DesktopVpnController.State.VERIFIED,
                otherSessionOperationPending = true,
            )
        }
        onNodeWithContentDescription("Отключить VPN").assertIsNotEnabled()
    }

    @Test
    fun `supported unconfigured engine keeps power clickable without an extra settings action`() = runComposeUiTest {
        var connectCount = 0
        val singboxSetupMessage = "Импортируйте или выберите профиль " + "Sing-box в его настройках."
        val setupMessage = mutableStateOf<String?>(null)
        unconfiguredEngineFixture = UnconfiguredEngineFixture(supported = true)
        setContent {
            home(
                profileError = setupMessage.value,
                manualEngineId = DesktopEngineOption.SINGBOX.name,
                selectedEngineAvailable = false,
                onConnect = {
                    connectCount++
                    setupMessage.value = singboxSetupMessage
                },
            )
        }

        onNodeWithContentDescription("Подключить VPN").assertIsEnabled().performClick()
        onNodeWithText("Ошибка").assertIsDisplayed()
        onNodeWithText("Подробнее").assertDoesNotExist()
        onNodeWithText("Открыть настройки движка").assertDoesNotExist()

        assertEquals(1, connectCount)
    }

    @Test
    fun `pending connection shows progress and cancel callback without connect`() = runComposeUiTest {
        var connectCount = 0
        var cancelCount = 0
        setContent {
            home(
                state = DesktopVpnController.State.STARTING,
                operationPending = true,
                showCancelConnect = true,
                onConnect = { connectCount++ },
                onCancelConnect = { cancelCount++ },
            )
        }

        onNodeWithText("Отменить подключение").assertDoesNotExist()
        onNodeWithContentDescription("Отменить подключение").assertIsEnabled().performClick()

        assertEquals(0, connectCount)
        assertEquals(1, cancelCount)
        onNodeWithText("Подключение…").assertIsDisplayed()
    }

    @Test
    fun `the home power control cancels a pending manual engine instead of reconnecting`() = runComposeUiTest {
        val actions = mutableListOf<String>()
        setContent {
            home(
                showCancelConnect = true,
                otherSessionLabel = "ByeDPI",
                otherSessionState = DesktopVpnController.State.STARTING,
                otherSessionOperationPending = true,
                onConnect = { actions += "connect" },
                onCancelConnect = { actions += "cancel" },
            )
        }

        onNodeWithText("Отменить подключение").assertDoesNotExist()
        onNodeWithContentDescription("Отменить подключение").assertIsEnabled().performClick()
        assertEquals(listOf("cancel"), actions)
    }

    @Test
    fun `failed connection presents error and routes power action to disconnect`() = runComposeUiTest {
        var disconnectCount = 0
        setContent {
            home(
                state = DesktopVpnController.State.FAILED,
                errorMessage = "Connection failed",
                onDisconnect = { disconnectCount++ },
            )
        }

        onNodeWithText("Ошибка").assertIsDisplayed()
        onNodeWithText("Подробнее").assertDoesNotExist()
        onNodeWithContentDescription("Отключить VPN").performClick()

        assertEquals(1, disconnectCount)
    }

    @Test
    fun `unverified home shows checking status and disconnect callback`() = runComposeUiTest {
        var disconnectCount = 0
        setContent {
            home(
                state = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                onDisconnect = { disconnectCount++ },
            )
        }

        onNodeWithText("Проверка подключения…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertDoesNotExist()
        onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()

        assertEquals(1, disconnectCount)
    }

    @Test
    fun `WARP status uses the shared engine subtitle without profile or counters`() = runComposeUiTest {
        val state = mutableStateOf(DesktopVpnController.State.VERIFIED)
        setContent {
            home(
                otherSessionLabel = "WARP",
                otherSessionState = state.value,
                warpState = DesktopWarpConnection.State.VERIFIED,
                warpProfileName = "Travel",
                warpTraffic = WarpTrafficFixture(peerHandshakeConfirmed = true, receivedBytes = 1536, sentBytes = 2048),
            )
        }

        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertIsDisplayed().assertTextEquals("WARP")
        onNodeWithText("WARP · Travel · Узел отвечает").assertDoesNotExist()
        runOnIdle { state.value = DesktopVpnController.State.ACTIVE_UNVERIFIED }
        waitForIdle()
        onNodeWithText("Проверка подключения…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertDoesNotExist()
    }

    @Test
    fun `home action and error presentation matrix covers secondary session and combined errors`() =
        runComposeUiTest {
            val actions = mutableListOf<String>()
            setContent {
                home(
                    otherSessionActive = true,
                    otherSessionLabel = "Другой движок",
                    otherSessionState = DesktopVpnController.State.VERIFIED,
                    onDisconnectOther = { actions += "disconnect-other" },
                )
            }

            onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()
            assertEquals(listOf("disconnect-other"), actions)

            setContent {
                home(
                    profileError = "Profile problem",
                    errorMessage = "Connection problem",
                    warpErrorMessage = "WARP problem",
                )
            }

            onNodeWithText("Переключить движок").assertDoesNotExist()
            onNodeWithText("Подробнее (3)").assertDoesNotExist()
            onNodeWithText("Скрыть").assertDoesNotExist()
            assertEquals(listOf("disconnect-other"), actions)
        }

    @Test
    fun `other engine shutdown shows disconnecting while its operation is pending`() = runComposeUiTest {
        setContent {
            home(
                otherSessionLabel = "WARP",
                otherSessionState = DesktopVpnController.State.STOPPING,
                otherSessionOperationPending = true,
            )
        }

        onNodeWithText("Отключение…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertDoesNotExist()
    }

    @Test
    fun `other engine startup keeps connecting status while its operation is pending`() = runComposeUiTest {
        setContent {
            home(
                otherSessionLabel = "WARP",
                otherSessionState = DesktopVpnController.State.STARTING,
                otherSessionOperationPending = true,
            )
        }

        onNodeWithText("Подключение…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertIsDisplayed().assertTextEquals("WARP")
    }

    @Test
    fun `expert engine chips select available engines`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("WARP")
        setContent {
            home(
                manualEngineId = selected.value,
                engineAutoPriority = listOf("BYEDPI", "WARP", "SINGBOX", "URNETWORK"),
                onManualEngineSelect = { selected.value = it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI").performScrollTo()
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertEquals("BYEDPI", selected.value)
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}URNETWORK")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals("URNETWORK", selected.value)
        onNodeWithText("Авто").performClick()

        assertEquals(null, selected.value)
    }

    @Test
    fun `removed Telegram WSS has no home shortcut`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("WARP")
        val explanations = mutableListOf<String>()
        setContent {
            home(
                manualEngineId = selected.value,
                onManualEngineSelect = { selected.value = it },
                onUnavailableEngine = { explanations += it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}TGWSS").assertDoesNotExist()
        assertEquals("WARP", selected.value)
        assertTrue(explanations.isEmpty())
    }

    @Test
    fun `manual chips outside Auto stay enabled and selection never opens settings`() =
        runComposeUiTest {
            val events = mutableListOf<String>()
            setContent {
                home(
                    manualEngineId = "WARP",
                    engineAutoPriority = listOf("WARP"),
                    onManualEngineSelect = { events += "select:$it" },
                )
            }

            for (id in listOf("OPERA", "URNETWORK", "FPTN", "SINGBOX")) {
                onNodeWithTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$id")
                    .performScrollTo()
                    .assertIsEnabled()
                    .performClick()
            }

            assertEquals(
                listOf(
                    "select:OPERA",
                    "select:URNETWORK",
                    "select:FPTN",
                    "select:SINGBOX",
                ),
                events,
            )
        }

    @Test
    fun `selecting a chip does not switch or disconnect the active session`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("SINGBOX")
        val actions = mutableListOf<String>()
        setContent {
            home(
                state = DesktopVpnController.State.ACTIVE_UNVERIFIED,

                manualEngineId = selected.value,
                selectedEngineAvailable = selected.value == "SINGBOX",
                onManualEngineSelect = { selected.value = it },
                onConnect = { actions += "connect" },
                onDisconnect = { actions += "disconnect" },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA").performScrollTo().performClick()

        onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
        assertEquals("OPERA", selected.value)
        assertEquals(emptyList<String>(), actions)
        onNodeWithText("Открыть настройки движка").assertDoesNotExist()
        onNodeWithText("Параметры движка").assertDoesNotExist()
    }

    @Test
    fun `unconfigured engine selection does not disconnect or open settings`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("SINGBOX")
        val events = mutableListOf<String>()
        setContent {
            home(
                state = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                manualEngineId = selected.value,
                onManualEngineSelect = {
                    selected.value = it
                    events += "select:$it"
                },
                onUnavailableEngine = { events += "settings:$it" },
                onConnect = { events += "connect" },
                onDisconnect = { events += "disconnect" },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo().performClick()

        onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
        assertEquals("GFVPN", selected.value)
        assertEquals(listOf("select:GFVPN"), events)
    }

    @Test
    fun `an unsupported gfVPN chip opens its explanation without replacing a working selection`() = runComposeUiTest {
        val events = mutableListOf<String>()
        setContent {
            home(
                state = DesktopVpnController.State.VERIFIED, manualEngineId = "SINGBOX",
                gfVpn = GfVpnHomeFixture(supported = false),
                onManualEngineSelect = { events += "select:$it" }, onUnavailableEngine = { events += "settings:$it" },
                onConnect = { events += "connect" }, onDisconnect = { events += "disconnect" },
            )
        }
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo().performClick()
        assertEquals(listOf("settings:GFVPN"), events)
        onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
    }

    @Test
    fun `a failed manual selection does not open setup`() = runComposeUiTest {
        val requestedSelections = mutableListOf<String?>()
        unconfiguredEngineFixture = UnconfiguredEngineFixture(selectionAccepted = false)
        setContent {
            home(
                onManualEngineSelect = { requestedSelections += it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA").performScrollTo().performClick()

        assertEquals(listOf("OPERA"), requestedSelections)
    }

    @Test
    fun `ordinary wheel reaches the last engine in a 460 dp window`() = runComposeUiTest {
        val engineIds = DesktopEngineOption.entries.map { it.name }
        setContent {
            home(engineAutoPriority = engineIds)
        }

        val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).fetchSemanticsNode().boundsInRoot
        val firstChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}AUTO").fetchSemanticsNode().boundsInRoot
        assertEquals(0f, row.left, 0.1f)
        assertEquals(row.width * 16f / 460f, firstChip.left, 1f)
        onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).assertIsDisplayed()
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).performMouseInput {
            moveTo(center)
            repeat(20) { scroll(1f) }
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").assertIsDisplayed()
    }

    @Test
    fun `dragging the horizontal thumb reaches the last engine`() = runComposeUiTest {
        val engineIds = DesktopEngineOption.entries.map { it.name }
        setContent {
            home(engineAutoPriority = engineIds)
        }

        onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).performMouseInput {
            moveTo(centerLeft.copy(x = 2f))
            press()
            moveTo(center)
            moveTo(centerRight)
            release()
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").assertIsDisplayed()
    }

    @Test
    fun `expert home selects unavailable gfVPN without interrupting the active session`() =
        runComposeUiTest {
            val selected = mutableStateOf<String?>("WARP")
            setContent {
                home(
                    state = DesktopVpnController.State.ACTIVE_UNVERIFIED,

                    manualEngineId = selected.value,
                    engineAutoPriority = listOf("WARP", "SINGBOX"),
                    onManualEngineSelect = { selected.value = it },
                )
            }

            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo()
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()
            assertEquals("GFVPN", selected.value)
            onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
            // As on Android, home shows no explanatory paragraphs; the reason lives in the engine settings page.
            onAllNodesWithText("gfVPN сейчас доступен только на Android", substring = true).assertCountEquals(0)
            onAllNodesWithText("Импортировать JSON-профиль").assertCountEquals(0)
            onAllNodesWithText("Настроить WARP").assertCountEquals(0)
        }

    @Test
    fun `auto connect ignores cancelled launch and uses latest callback on availability change`() = runComposeUiTest {
        mainClock.autoAdvance = false
        data class Launch(val requested: Boolean, val available: Boolean, val generation: Int)

        val state = mutableStateOf(Launch(requested = false, available = false, generation = 1))
        var rendered: Launch? = null
        val events = mutableListOf<String>()
        setContent {
            val current = state.value
            home(
                selectedEngineAvailable = current.available,
                autoConnectAtLaunch = current.requested,
                onAutoConnectHandled = { events += "handled" },
                onAutoConnectUnavailable = { events += "unavailable" },
                onConnect = { error("Launch must not use manual connect") },
                onAutoConnect = { events += "connect-${current.generation}" },
            )
            SideEffect { rendered = current }
        }

        fun render(next: Launch) {
            runOnIdle { state.value = next }
            waitUntil(timeoutMillis = 2_000) {
                mainClock.advanceTimeByFrame()
                runOnIdle { rendered == next }
            }
        }

        val pending = Launch(requested = true, available = false, generation = 1)
        render(pending)
        mainClock.advanceTimeBy(1_000)
        render(pending.copy(requested = false))
        mainClock.advanceTimeBy(10_500)
        waitForIdle()
        assertEquals(emptyList<String>(), events)

        render(pending)
        mainClock.advanceTimeBy(1_000)
        val ready = pending.copy(available = true, generation = 2)
        render(ready)
        mainClock.advanceTimeBy(500)
        waitForIdle()
        assertEquals(listOf("handled", "connect-2"), events)

        render(ready.copy(available = false))
        mainClock.advanceTimeBy(500)
        render(ready)
        mainClock.advanceTimeBy(10_500)
        waitForIdle()
        assertEquals(listOf("handled", "connect-2"), events)
    }

    @Test
    fun `access checks replace stale success labels without changing the session stop action`() = runComposeUiTest {
        var stops = 0
        setContent {
            home(
                otherSessionActive = true,
                otherSessionLabel = "Opera",
                otherSessionState = DesktopVpnController.State.VERIFIED,
                onDisconnectOther = { stops++ },
            )
        }

        listOf(
            Triple(DesktopHomeAccess.Standard, "Подключено", "Opera"),
            Triple(DesktopHomeAccess.Checking, "Проверка подключения…", "Opera"),
            Triple(DesktopHomeAccess.Recovering, "Восстановление: проверка сети…", "Opera"),
            Triple(DesktopHomeAccess.RecoveryExhausted, "Доступ в интернет не подтверждён", "Opera"),
            Triple(DesktopHomeAccess.Confirmed, "Подключено", "Opera"),
            Triple(DesktopHomeAccess.Unconfirmed, "Доступ в интернет не подтверждён", "Opera"),
            Triple(DesktopHomeAccess.Failed, "Ошибка", "Opera"),
            Triple(DesktopHomeAccess.Standard, "Подключено", "Opera"),
        ).forEach { (state, title, description) ->
            runOnIdle { access.value = state }
            waitForIdle()
            onNodeWithText(title).assertIsDisplayed()
            onNodeWithText(description).assertIsDisplayed()
            if (state == DesktopHomeAccess.RecoveryExhausted) {
                onNodeWithText("Отключите VPN и подключите снова.", substring = true).assertIsDisplayed()
            }
            onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()
        }
        assertEquals(8, stops)
    }

    @Test
    fun `power control transfers ownership between sessions and cancellation overrides both pending flags`() =
        runComposeUiTest {
            val primary = mutableStateOf(false)
            val secondary = mutableStateOf(true)
            val pending = mutableStateOf(false)
            val otherPending = mutableStateOf(false)
            val cancel = mutableStateOf(false)
            val events = mutableListOf<String>()
            setContent {
                home(
                    state = if (primary.value) {
                        DesktopVpnController.State.VERIFIED
                    } else {
                        DesktopVpnController.State.STOPPED
                    },
                    operationPending = pending.value,
                    otherSessionActive = secondary.value,
                    otherSessionOperationPending = otherPending.value,
                    selectedEngineAvailable = false,
                    showCancelConnect = cancel.value,
                    onConnect = { error("Unavailable engine must not start") },
                    onDisconnect = { events += "primary" },
                    onDisconnectOther = { events += "secondary" },
                    onCancelConnect = { events += "cancel" },
                )
            }

            val disconnect = onNodeWithContentDescription("Отключить VPN")
            disconnect.assertIsEnabled().performClick()
            runOnIdle { primary.value = true }
            disconnect.assertIsEnabled().performClick()
            runOnIdle { pending.value = true }
            disconnect.assertIsNotEnabled()
            runOnIdle { otherPending.value = true }
            disconnect.assertIsNotEnabled()
            runOnIdle { cancel.value = true }
            onNodeWithContentDescription("Отменить подключение").assertIsEnabled().performClick()
            runOnIdle {
                pending.value = false
                cancel.value = false
                primary.value = false
            }
            disconnect.assertIsNotEnabled()
            runOnIdle { otherPending.value = false }
            disconnect.assertIsEnabled().performClick()
            runOnIdle { secondary.value = false }
            onNodeWithContentDescription("Подключить VPN").assertIsNotEnabled()
            assertEquals(listOf("secondary", "primary", "cancel", "secondary"), events)
        }

    @Test
    fun `auto connect starts when engine is available`() = runComposeUiTest {
        var handledCount = 0
        var connectCount = 0
        var unavailableCount = 0
        setContent {
            home(
                selectedEngineAvailable = true,
                autoConnectAtLaunch = true,
                onAutoConnectHandled = { handledCount++ },
                onAutoConnectUnavailable = { unavailableCount++ },
                onConnect = { error("Launch must not use manual connect") },
                onAutoConnect = { connectCount++ },
            )
        }
        waitForIdle()

        assertEquals(1, handledCount)
        assertEquals(1, connectCount)
        assertEquals(0, unavailableCount)
    }

    @Test
    fun `auto connect reports unavailable after waiting for an engine`() = runComposeUiTest {
        mainClock.autoAdvance = false
        var handledCount = 0
        var connectCount = 0
        var unavailableCount = 0
        setContent {
            home(
                selectedEngineAvailable = false,
                autoConnectAtLaunch = true,
                onAutoConnectHandled = { handledCount++ },
                onAutoConnectUnavailable = { unavailableCount++ },
                onConnect = { error("Launch must not use manual connect") },
                onAutoConnect = { connectCount++ },
            )
        }

        mainClock.advanceTimeBy(10_001)
        waitForIdle()

        assertEquals(1, handledCount)
        assertEquals(0, connectCount)
        assertEquals(1, unavailableCount)
    }

    @Composable
    private fun homeWithIpMetadata(ipMetadata: DesktopConnectionIpMetadata, compactWindow: Boolean = false) {
        Column(Modifier.size(if (compactWindow) 340.dp else 460.dp, if (compactWindow) 640.dp else 800.dp)) {
            OzeroDesktopTheme {
                HomePage(
                    modifier = Modifier.weight(1f),
                    model = DesktopHomePageModel(
                        profileError = null,
                        session = DesktopHomePageSession(
                            connection = DesktopHomePageConnection(
                                snapshot = SingboxDesktopConnection.Snapshot(
                                    state = DesktopVpnController.State.VERIFIED,
                                    operationPending = false,
                                    disconnecting = false,
                                    errorMessage = null,
                                ),
                                activeProxyEndpoint = null,
                                ipMetadata = ipMetadata,
                            ),
                            warpSnapshot = DesktopWarpConnection.Snapshot(
                                state = DesktopWarpConnection.State.STOPPED,
                                operationPending = false,
                                errorMessage = null,
                                activeProfileName = null,
                                peerHandshakeConfirmed = false,
                                receivedBytes = null,
                                sentBytes = null,
                            ),
                            otherSession = DesktopHomeOtherSession(
                                active = false,
                                label = null,
                                state = DesktopVpnController.State.STOPPED,
                                operationPending = false,
                            ),
                            liveTraffic = DesktopLiveTraffic(
                                hasTrafficSample = true,
                                rxBytes = 1_048_576,
                                txBytes = 2048,
                            ),
                        ),
                        controls = DesktopHomePageControls(
                            manualEngineId = null,
                            engineAutoPriority = listOf("WARP", "SINGBOX"),
                            selectedEngineAvailable = true,
                            selectedEngineSupported = false,
                        ),
                        autoConnectAtLaunch = false,
                        showCancelConnect = false,
                    ),
                    actions = DesktopHomePageActions(
                        onAutoConnectHandled = {},
                        onAutoConnectUnavailable = {},
                        onManualEngineSelect = { true },
                        onCancelConnect = {},
                        onConnect = {},
                        onDisconnect = {},
                        onDisconnectOther = {},
                        onOpenManualEngineSettings = {},
                    ),
                    dock = { compact ->
                        if (compactWindow) DesktopDock(DesktopTab.Home, compact) {}
                    },
                )
            }
        }
    }

    @Composable
    @Suppress("LongParameterList")
    private fun home(
        state: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        operationPending: Boolean = false,
        errorMessage: String? = null,
        profileError: String? = null,
        warpErrorMessage: String? = null,
        manualEngineId: String? = null,
        engineAutoPriority: List<String> = listOf("WARP", "SINGBOX"),
        selectedEngineAvailable: Boolean = true,
        autoConnectAtLaunch: Boolean = false,
        showCancelConnect: Boolean = false,
        compact: Boolean = false,
        otherSessionActive: Boolean = false,
        otherSessionLabel: String? = null,
        otherSessionState: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        otherSessionOperationPending: Boolean = false,
        warpState: DesktopWarpConnection.State = DesktopWarpConnection.State.STOPPED,
        warpProfileName: String? = null,
        warpTraffic: WarpTrafficFixture = WarpTrafficFixture(),
        onAutoConnectHandled: () -> Unit = {},
        onAutoConnectUnavailable: () -> Unit = {},
        onAutoConnect: () -> Unit = {},
        onManualEngineSelect: (String?) -> Unit = {},
        onUnavailableEngine: (String) -> Unit = {},
        gfVpn: GfVpnHomeFixture = GfVpnHomeFixture(),
        languageTag: String = "ru",
        onConnect: () -> Unit = {},
        onDisconnect: () -> Unit = {},
        onCancelConnect: () -> Unit = {},
        onDisconnectOther: () -> Unit = {},
    ) {
        Box(Modifier.size(if (compact) 340.dp else 460.dp, 800.dp)) {
            OzeroDesktopTheme(languageTag = languageTag) {
                startupAndHome(
                    model = DesktopHomePageModel(
                        profileError = profileError,
                        session = DesktopHomePageSession(
                            connection = DesktopHomePageConnection(
                                snapshot = SingboxDesktopConnection.Snapshot(
                                    state = state,
                                    operationPending = operationPending,
                                    disconnecting = false,
                                    errorMessage = errorMessage,
                                ),
                                activeProxyEndpoint = null,
                                ipMetadata = null,
                            ),
                            warpSnapshot = DesktopWarpConnection.Snapshot(
                                state = warpState,
                                operationPending = false,
                                errorMessage = warpErrorMessage,
                                activeProfileName = warpProfileName,
                                peerHandshakeConfirmed = warpTraffic.peerHandshakeConfirmed,
                                receivedBytes = warpTraffic.receivedBytes,
                                sentBytes = warpTraffic.sentBytes,
                            ),
                            otherSession = DesktopHomeOtherSession(
                                active = otherSessionActive,
                                label = otherSessionLabel,
                                state = otherSessionState,
                                operationPending = otherSessionOperationPending,
                            ),
                            access = access.value,
                            liveTraffic = DesktopLiveTraffic.EMPTY,
                        ),
                        controls = DesktopHomePageControls(
                            manualEngineId = manualEngineId,
                            engineAutoPriority = engineAutoPriority,
                            selectedEngineAvailable = selectedEngineAvailable,
                            selectedEngineSupported = unconfiguredEngineFixture.supported,
                            gfVpnSupported = gfVpn.supported,
                        ),
                        autoConnectAtLaunch = autoConnectAtLaunch,
                        showCancelConnect = showCancelConnect,
                    ),
                    actions = DesktopHomePageActions(
                        onAutoConnectHandled = onAutoConnectHandled,
                        onAutoConnectUnavailable = onAutoConnectUnavailable,
                        onAutoConnect = onAutoConnect,
                        onManualEngineSelect = {
                            onManualEngineSelect(it)
                            unconfiguredEngineFixture.selectionAccepted
                        },
                        onCancelConnect = onCancelConnect,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                        onDisconnectOther = onDisconnectOther,
                        onOpenManualEngineSettings = onUnavailableEngine,
                        onBrowseGfVpn = gfVpn.onBrowse,
                        onQuickStartGfVpn = gfVpn.onQuickStart,
                    ),
                )
            }
        }
    }

    @Composable
    private fun startupAndHome(model: DesktopHomePageModel, actions: DesktopHomePageActions) {
        DesktopStartupAutoConnect(model, actions)
        HomePage(model = model, actions = actions)
    }
}
