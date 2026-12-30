package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.desktop.DesktopHomeScreenFixture.WarpTrafficFixture
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_GROUP_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomeScreenTest {
    private val fixture = DesktopHomeScreenFixture()

    @Test
    fun `compact expert home keeps power and engine controls visible from the top`() = runComposeUiTest {
        setContent { fixture.home(compact = true) }
        onNodeWithText("Отключено").assertTopPositionInRootIsEqualTo(8.dp)
        onNodeWithTag("power_disc").assertIsDisplayed().assertHasClickAction()
        val status = onNodeWithText("Отключено").getUnclippedBoundsInRoot()
        val power = onNodeWithTag("power_disc").getUnclippedBoundsInRoot()
        assertTrue(power.top >= status.bottom)
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).assertIsDisplayed()
    }

    @Test
    fun `compact home selects shared traffic period`() = runComposeUiTest {
        setContent { fixture.home(compact = true) }
        onNodeWithTag("desktop_traffic_chart").performScrollTo().assertIsDisplayed()
        onNodeWithText("5м").performScrollTo().performClick().assertIsSelected()
    }

    @Test
    fun `regular home selects shared traffic period`() = runComposeUiTest {
        setContent { fixture.home(compact = false) }
        onNodeWithTag("desktop_traffic_chart").assertIsDisplayed()
        onNodeWithText("5м").performScrollTo().performClick().assertIsSelected()
    }

    @Test
    fun `idle expert home keeps the full disc and zero chart but unavailable live counters stay explicit`() =
        runComposeUiTest {
            val state = mutableStateOf(DesktopVpnController.State.STOPPED)
            setContent {
                Column(Modifier.size(340.dp, 640.dp)) {
                    Box(Modifier.weight(1f)) {
                        fixture.home(state = state.value, compact = true)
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
            onNodeWithText("Счётчики трафика недоступны").assertDoesNotExist()
            onAllNodes(
                hasText("—") and hasAnyAncestor(hasTestTag(MainScreenTestTags.TRAFFIC_CHART_Y_AXIS)),
                useUnmergedTree = true,
            ).assertCountEquals(3)
            onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertDoesNotExist()
        }

    @Test
    fun `starting and failed home keep chart controls without presenting idle counters`() = runComposeUiTest {
        val state = mutableStateOf(DesktopVpnController.State.STARTING)
        setContent { fixture.home(state = state.value, compact = true) }
        onNodeWithTag("desktop_traffic_chart").assertExists()
        onNodeWithTag("desktop_traffic_periods").assertExists()
        onAllNodes(
            hasText("—") and hasAnyAncestor(hasTestTag(MainScreenTestTags.TRAFFIC_CHART_Y_AXIS)),
            useUnmergedTree = true,
        ).assertCountEquals(3)
        onNodeWithText("now", useUnmergedTree = true).assertExists()
        onNodeWithText("Счётчики трафика недоступны").assertDoesNotExist()
        onNodeWithText("↓ 0 B/s  ↑ 0 B/s").assertDoesNotExist()
        runOnIdle {
            state.value = DesktopVpnController.State.STOPPED
            fixture.access.value = DesktopHomeAccess.Failed
        }
        onNodeWithTag("desktop_traffic_chart").assertExists()
        onNodeWithTag("desktop_traffic_periods").assertExists()
        onAllNodes(
            hasText("—") and hasAnyAncestor(hasTestTag(MainScreenTestTags.TRAFFIC_CHART_Y_AXIS)),
            useUnmergedTree = true,
        ).assertCountEquals(3)
        onNodeWithText("now", useUnmergedTree = true).assertExists()
        onNodeWithText("Счётчики трафика недоступны").assertDoesNotExist()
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
        setContent { fixture.home(compact = true) }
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
    fun `WARP status uses the shared engine subtitle without profile or counters`() = runComposeUiTest {
        val state = mutableStateOf(DesktopVpnController.State.VERIFIED)
        setContent {
            fixture.home(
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
        onNodeWithText("Подключение к WARP…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertDoesNotExist()
    }

    @Test
    fun `access checks replace stale success labels without changing the session stop action`() = runComposeUiTest {
        var stops = 0
        setContent {
            fixture.home(
                otherSessionActive = true,
                otherSessionLabel = "Opera",
                otherSessionState = DesktopVpnController.State.VERIFIED,
                onDisconnectOther = { stops++ },
            )
        }

        listOf(
            Triple(DesktopHomeAccess.Standard, "Подключено", "Opera"),
            Triple(DesktopHomeAccess.Checking, "Подключение…", "Opera"),
            Triple(DesktopHomeAccess.Recovering, "Переподключение…", "Opera"),
            Triple(DesktopHomeAccess.RecoveryExhausted, "Ошибка", "Opera"),
            Triple(DesktopHomeAccess.Confirmed, "Подключено", "Opera"),
            Triple(DesktopHomeAccess.Unconfirmed, "Подключение…", "Opera"),
            Triple(DesktopHomeAccess.Failed, "Ошибка", "Opera"),
            Triple(DesktopHomeAccess.Standard, "Подключено", "Opera"),
        ).forEach { (state, title, description) ->
            runOnIdle { fixture.access.value = state }
            waitForIdle()
            onNodeWithText(title).assertIsDisplayed()
            onNodeWithText(description).assertIsDisplayed()
            onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()
        }
        assertEquals(8, stops)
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
                    dock = if (compactWindow) desktopHomeDock(DesktopTab.Home) {} else null,
                )
            }
        }
    }
}
