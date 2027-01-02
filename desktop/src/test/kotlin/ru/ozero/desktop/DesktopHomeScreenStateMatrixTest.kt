package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.homeComparisonEngineOrder
import ru.ozero.app.ui.components.visibleTransportOrder
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.desktopManualEngineChipOrder
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

@OptIn(ExperimentalTestApi::class)
class DesktopHomeScreenStateMatrixTest {
    @Test
    fun `idle home at 360 by 640 dp for Android comparison`() = captureIdleHome(640)

    @Test
    fun `idle home at 360 by 720 dp for Android comparison`() = captureIdleHome(720)

    private fun captureIdleHome(height: Int) = runComposeUiTest {
        assertComparisonEngineOrder()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, height.dp).testTag("home_comparison_viewport")) {
                    OzeroDesktopBackground(OzeroDesktopBackdropState.Off) {
                        HomePage(
                            model = model(
                                engineOrder = homeComparisonEngineOrder.map { it.name },
                            ),
                            actions = actions(),
                            dock = desktopHomeDock(DesktopTab.Home) {},
                        )
                    }
                }
            }
        }
        val viewport = onNodeWithTag("home_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        assertEquals(height.dp, bounds.bottom - bounds.top)
        onNodeWithText("Отключено").assertIsDisplayed()
        onNodeWithTag("bottom_dock").assertIsDisplayed()
        onNodeWithTag(DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + "AUTO").assertIsDisplayed().assertIsSelected()
        saveComparisonScreenshot(viewport, "home-idle-360x$height.png")
        val scrollbar = onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG)
        if (height < 720) scrollbar.performScrollTo()
        scrollbar.assertIsDisplayed()
        val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).getUnclippedBoundsInRoot()
        val thumb = scrollbar.getUnclippedBoundsInRoot()
        val dock = onNodeWithTag("bottom_dock").getUnclippedBoundsInRoot()
        assertTrue(row.bottom <= thumb.top)
        assertTrue(thumb.bottom <= dock.top)
        if (height == 720) {
            assertEquals(8.dp, dock.top - row.bottom)
            assertEquals(4.dp, thumb.bottom - thumb.top)
        }
        scrollbar.performMouseInput {
            moveTo(centerLeft.copy(x = 2f))
            press()
            moveTo(centerRight)
            release()
        }
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").assertIsDisplayed()
        onNodeWithTag("bottom_dock").assertIsDisplayed()
        (listOf("AUTO") + visibleTransportOrder(homeComparisonEngineOrder).map { it.name }).forEach { id ->
            val chip = onNodeWithTag(DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + id).performScrollTo().assertIsDisplayed()
            if (id == "AUTO") chip.assertIsSelected()
        }
    }

    @Test
    fun `connected home at 360 by 720 dp for Android comparison`() = captureStateForAndroidComparison(true)

    @Test
    fun `failed home at 360 by 720 dp for Android comparison`() = captureStateForAndroidComparison(false)

    private fun captureStateForAndroidComparison(connected: Boolean) = runComposeUiTest {
        assertComparisonEngineOrder()
        var clicks = 0
        val policySession = DesktopPolicyRuntime.PolicySession(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), "WARP", "1.1.1.1",
        )
        val metadata = if (connected) {
            DesktopConnectionIpMetadata(
                "WARP", DesktopIpInfo("192.0.2.7", "Example", "DE", "Town"), session = policySession,
            )
        } else {
            null
        }
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("home_comparison_viewport")) {
                    OzeroDesktopBackground(
                        if (connected) OzeroDesktopBackdropState.Connected else OzeroDesktopBackdropState.Off,
                    ) {
                        HomePage(
                            model = comparisonModel(connected, metadata),
                            actions = actions(onConnect = { clicks++ }, onRefresh = { clicks++ }),
                            dock = desktopHomeDock(DesktopTab.Home) {},
                        )
                    }
                }
            }
        }
        val viewport = onNodeWithTag("home_comparison_viewport").assertIsDisplayed()
        val name = if (connected) "connected" else "failed"
        val selected = if (connected) "WARP" else "SINGBOX"
        onNodeWithTag("desktop_traffic_stats").assertExists()
        if (!connected) {
            val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
            val chip = onNodeWithTag(DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + selected)
                .assertIsSelected().assertIsDisplayed()
            val rowBounds = row.fetchSemanticsNode().boundsInRoot
            val chipBounds = chip.fetchSemanticsNode().boundsInRoot
            assertTrue(chipBounds.left >= rowBounds.left && chipBounds.right <= rowBounds.right)
            val target = rowBounds.right - 16f * density.density
            val scroll = onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and
                    hasAnyAncestor(hasTestTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)),
                useUnmergedTree = true,
            )
            scroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(chipBounds.right - target, 0f) }
            assertEquals(target, chip.fetchSemanticsNode().boundsInRoot.right, 1f)
        }
        saveComparisonScreenshot(viewport, "home-$name-360x720.png")
        (listOf("AUTO") + visibleTransportOrder(homeComparisonEngineOrder).map { it.name }).forEach { id ->
            val chip = onNodeWithTag(DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + id).performScrollTo().assertIsDisplayed()
            if (id == selected) chip.assertIsSelected()
        }
        if (connected) {
            onNodeWithText("Подключено").assertIsDisplayed()
            onNodeWithText("192.0.2.7").assertIsDisplayed().performClick()
        } else {
            onNodeWithText("Ошибка").assertIsDisplayed()
            onNodeWithText("Выходной узел").assertDoesNotExist()
            onNodeWithTag("power_disc").assertHasClickAction().performClick()
        }
        runOnIdle { assertEquals(1, clicks) }
    }

    private fun comparisonModel(connected: Boolean, metadata: DesktopConnectionIpMetadata?) = model(
        otherSessionActive = connected,
        otherSessionLabel = if (connected) "WARP" else null,
        otherSessionState = if (connected) DesktopVpnController.State.VERIFIED else DesktopVpnController.State.STOPPED,
        retry = RetryScenario(
            if (connected) DesktopVpnController.State.STOPPED else DesktopVpnController.State.FAILED,
            manualEngineId = if (connected) "WARP" else "SINGBOX",
            cleanupComplete = true,
        ),
        engineOrder = homeComparisonEngineOrder.map { it.name },
        ipMetadata = metadata,
        access = if (connected) DesktopHomeAccess.Confirmed else DesktopHomeAccess.Standard,
        liveTraffic = DesktopLiveTraffic(hasTrafficSample = true, hasSpeedSample = true),
    )

    private fun assertComparisonEngineOrder() {
        assertEquals(
            visibleTransportOrder(homeComparisonEngineOrder),
            desktopManualEngineChipOrder(homeComparisonEngineOrder.map { it.name }),
        )
    }

    @Test
    fun `failed home reveals the selected engine in Arabic`() = checkFailedSelection("ar", 360)

    @Test
    fun `failed home keeps the selected engine visible as the window narrows`() =
        checkFailedSelection("ru", 540, 360)

    private fun checkFailedSelection(language: String, vararg widths: Int) = runComposeUiTest {
        var width by mutableStateOf(widths.first().dp)
        val failed = comparisonModel(connected = false, metadata = null)
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                Box(Modifier.size(width, 720.dp)) {
                    HomePage(
                        model = failed,
                        actions = actions(),
                        dock = desktopHomeDock(DesktopTab.Home) {},
                    )
                }
            }
        }
        for (target in widths) {
            runOnIdle { width = target.dp }
            waitForIdle()
            val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).getUnclippedBoundsInRoot()
            val selected = onNodeWithTag(DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + "SINGBOX")
                .assertIsSelected().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(selected.left >= row.left && selected.right <= row.right, "$selected outside $row")
        }
    }

    @Test
    fun `connected home preserves dock captions and scrolls to engine controls at 360 by 720 dp`() = runComposeUiTest {
        val scroll = ScrollState(0)
        val metadata = DesktopConnectionIpMetadata(
            "WARP", DesktopIpInfo("192.0.2.7", "Example", "DE", "Town"),
            session = DesktopPolicyRuntime.PolicySession(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), "WARP", "1.1.1.1",
            ),
        )
        fun unexpected(): Nothing = error("Unexpected action in a passive Home layout test")
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 720.dp)) {
                    HomePage(
                        model = comparisonModel(connected = true, metadata = metadata),
                        actions = DesktopHomePageActions(
                            onAutoConnectHandled = { unexpected() }, onAutoConnectUnavailable = { unexpected() },
                            onManualEngineSelect = { unexpected() }, onCancelConnect = { unexpected() },
                            onConnect = { unexpected() }, onDisconnect = { unexpected() },
                            onDisconnectOther = { unexpected() }, onOpenManualEngineSettings = { unexpected() },
                            onAutoConnect = { unexpected() }, onRefreshIp = { unexpected() },
                        ),
                        homeScrollState = scroll,
                        dock = desktopHomeDock(DesktopTab.Home) { unexpected() },
                    )
                }
            }
        }
        val dockNode = onNodeWithTag("bottom_dock").assertIsDisplayed()
        val dock = dockNode.getUnclippedBoundsInRoot()
        val labels = listOf(
            "home" to "Главная", "servers" to "Параметры",
            "split_tunnel" to "Туннелирование", "settings" to "Настройки",
        )
        for ((id, label) in labels) {
            val tab = onNodeWithTag("bottom_dock_tab_$id").assertIsDisplayed().getUnclippedBoundsInRoot()
            val text = onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(tab.bottom - tab.top >= 48.dp)
            assertEquals(16.dp, text.bottom - text.top)
            assertTrue(text.top >= tab.top && text.bottom <= tab.bottom)
            assertTrue(tab.top >= dock.top && tab.bottom <= dock.bottom && dock.bottom <= 720.dp)
        }
        val status = onNodeWithText("Подключено").assertIsDisplayed()
        onNodeWithText("192.0.2.7").assertIsDisplayed()
        onNodeWithTag("desktop_traffic_stats").assertIsDisplayed()
        status.performMouseInput { scroll(100f) }
        val thumb = onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).assertIsDisplayed().getUnclippedBoundsInRoot()
        val chip = onNodeWithTag(DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + "WARP").assertIsDisplayed().assertIsSelected()
            .getUnclippedBoundsInRoot()
        runOnIdle { assertTrue(scroll.value > 0) }
        assertTrue(chip.bottom <= thumb.top && thumb.bottom <= dock.top)
        assertEquals(dock, dockNode.getUnclippedBoundsInRoot())
        labels.forEach { (_, label) -> onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed() }
        onNodeWithTag("power_disc").performMouseInput { scroll(-100f) }
        runOnIdle { assertEquals(0, scroll.value) }
        status.assertIsDisplayed()
        onNodeWithText("192.0.2.7").assertIsDisplayed()
        assertEquals(dock, dockNode.getUnclippedBoundsInRoot())
    }

    @Test
    fun `connected regular home keeps dock visible at 460 by 763 dp`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 763.dp)) {
                    HomePage(
                        model = model(retry = RetryScenario(DesktopVpnController.State.VERIFIED)),
                        actions = actions(),
                        dock = desktopHomeDock(DesktopTab.Home) {},
                    )
                }
            }
        }
        val dock = onNodeWithTag("bottom_dock").assertIsDisplayed().getUnclippedBoundsInRoot()
        val scrollbar = onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(dock.bottom <= 763.dp)
        assertTrue(scrollbar.bottom <= dock.top)
    }

    @Test
    fun `small failed window keeps the dock and engine selection reachable`() = runComposeUiTest {
        val selectedTabs = mutableListOf<DesktopTab>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(260.dp, 400.dp)) {
                    HomePage(
                        model = model(retry = RetryScenario(DesktopVpnController.State.FAILED)),
                        actions = actions(),
                        dock = desktopHomeDock(DesktopTab.Home, selectedTabs::add),
                    )
                }
            }
        }
        onNodeWithText("Ошибка").assertIsDisplayed()
        onNodeWithTag("power_disc").assertIsDisplayed()
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).performScrollTo().assertIsDisplayed()
        onNodeWithTag("bottom_dock_tab_servers").assertIsDisplayed().performClick()
        onNodeWithTag("bottom_dock_tab_split_tunnel").assertIsDisplayed().performClick()
        onNodeWithTag("bottom_dock_tab_settings").assertIsDisplayed().performClick()
        assertEquals(listOf(DesktopTab.Servers, DesktopTab.SplitTunnel, DesktopTab.Settings), selectedTabs)
    }

    @Test
    fun `failed sessions retry only after confirmed cleanup for automatic and manual selection`() {
        listOf(null, "SINGBOX").forEach { engine ->
            assertEquals(
                DesktopPowerAction.STOP,
                model(retry = RetryScenario(DesktopVpnController.State.FAILED, engine, false)).powerAction(),
            )
            assertEquals(
                DesktopPowerAction.START,
                model(
                    retry = RetryScenario(DesktopVpnController.State.FAILED, engine, true),
                ).powerAction(),
            )
            assertEquals(
                DesktopPowerAction.STOP_OTHER,
                model(otherSessionActive = true, otherSessionState = DesktopVpnController.State.FAILED).powerAction(),
            )
            assertEquals(
                DesktopPowerAction.START,
                model(
                    otherSessionActive = true,
                    otherSessionState = DesktopVpnController.State.FAILED,
                    retry = RetryScenario(manualEngineId = engine, cleanupComplete = true),
                ).powerAction(),
            )
        }
        assertEquals(
            DesktopPowerAction.BUSY,
            model(
                otherSessionActive = true,
                otherSessionState = DesktopVpnController.State.FAILED,
                otherSessionOperationPending = true,
                retry = RetryScenario(cleanupComplete = true),
            ).powerAction(),
        )
    }

    @Test
    fun `other engine status matrix prioritizes stopping and pending operation states`() = runComposeUiTest {
        var otherState by mutableStateOf(DesktopVpnController.State.STOPPED)
        var otherPending by mutableStateOf(false)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    HomePage(
                        model = model(
                            otherSessionActive = true,
                            otherSessionLabel = "FPTN",
                            otherSessionState = otherState,
                            otherSessionOperationPending = otherPending,
                        ),
                        actions = actions(),
                    )
                }
            }
        }

        val cases = listOf(
            Triple(DesktopVpnController.State.STOPPED, false, "Подключение…"),
            Triple(DesktopVpnController.State.STARTING, false, "Подключение…"),
            Triple(DesktopVpnController.State.STARTING, true, "Подключение…"),
            Triple(DesktopVpnController.State.ACTIVE_UNVERIFIED, false, "Подключение…"),
            Triple(DesktopVpnController.State.VERIFIED, false, "Подключено"),
            Triple(DesktopVpnController.State.STOPPING, true, "Отключение…"),
            Triple(DesktopVpnController.State.FAILED, false, "Ошибка"),
        )

        cases.forEach { (state, pending, expectedStatus) ->
            runOnIdle {
                otherState = state
                otherPending = pending
            }
            waitForIdle()
            onNodeWithText(expectedStatus).assertIsDisplayed()
        }
    }

    @Test
    fun `switching shows the transition and previous engine`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    HomePage(
                        model = model(switching = true),
                        actions = actions(),
                    )
                }
            }
        }
        onNodeWithText("Переключение…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertTextEquals("WARP")
    }

    @Test
    fun `Opera startup keeps a steady disc while progress and cancellation stay visible`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val attempt = DesktopConnectProgress("OPERA", { _, _, _ -> }, { _, _, _ -> })
        var active by mutableStateOf(true)
        var stopping by mutableStateOf(false)
        setContent {
            OzeroDesktopTheme {
                // Fix the compositing surface so the disc is compared over identical opaque pixels.
                Box(Modifier.size(340.dp, 640.dp).background(Color(0xFF10141F))) {
                    HomePage(
                        model = startupModel(active, stopping, attempt),
                        actions = actions(onCancel = attempt::requestCancellation),
                    )
                }
            }
        }

        fun discPixels(): IntArray {
            val image = onNodeWithTag("power_disc").captureToImage()
            return IntArray(image.width * image.height).also { image.readPixels(it) }
        }

        mainClock.advanceTimeBy(500)
        assertEquals(DesktopConnectPhase.PREPARING, attempt.phase)
        onNodeWithText("Подключение…").assertIsDisplayed()
        onNodeWithText("Для отмены нажмите", substring = true).assertDoesNotExist()
        runOnIdle { attempt.advance(DesktopConnectPhase.STARTING) }
        mainClock.advanceTimeBy(500)
        assertEquals(DesktopConnectPhase.STARTING, attempt.phase)
        onNodeWithText("Подключение…").assertIsDisplayed()
        val before = discPixels()
        val bounds = onNodeWithTag("power_disc").getUnclippedBoundsInRoot()
        // The translucent disc is composited over the halo, whose reverse cycle is 4,400 ms.
        val beforeTime = mainClock.currentTime
        mainClock.advanceTimeBy(1_088)
        assertEquals(bounds, onNodeWithTag("power_disc").getUnclippedBoundsInRoot())
        mainClock.advanceTimeBy(3_312)
        assertEquals(4_400L, mainClock.currentTime - beforeTime)
        assertArrayEquals(before, discPixels())
        assertEquals(bounds, onNodeWithTag("power_disc").getUnclippedBoundsInRoot())
        mainClock.advanceTimeBy(9_000)
        onNodeWithText("Для отмены нажмите", substring = true).assertDoesNotExist()
        onNodeWithContentDescription("Отменить подключение").performClick()
        runOnIdle {
            assertTrue(attempt.cancelling)
            stopping = true
        }
        mainClock.advanceTimeBy(500)
        onNodeWithText("Отключение…").assertIsDisplayed()
        onNodeWithText("Отменяем подключение…").assertDoesNotExist()
        runOnIdle { active = false }
        mainClock.advanceTimeBy(500)
        onNodeWithTag("desktop-connect-progress").assertDoesNotExist()
        onNodeWithContentDescription("Отменить подключение").assertDoesNotExist()
        onNodeWithText("Отключено").assertIsDisplayed()
    }

    @Test
    fun `Opera startup animates the connecting halo without resizing the disc`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val attempt = DesktopConnectProgress("OPERA", { _, _, _ -> }, { _, _, _ -> })
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(340.dp, 640.dp).background(Color(0xFF10141F))) {
                    HomePage(model = startupModel(true, false, attempt), actions = actions())
                }
            }
        }
        mainClock.advanceTimeBy(1_000)
        val disc = onNodeWithTag("power_disc")
        val bounds = disc.getUnclippedBoundsInRoot()
        val before = disc.captureToImage().let { image ->
            IntArray(image.width * image.height).also { image.readPixels(it) }
        }
        mainClock.advanceTimeBy(1_100)
        val after = disc.captureToImage().let { image ->
            IntArray(image.width * image.height).also { image.readPixels(it) }
        }
        assertEquals(bounds, disc.getUnclippedBoundsInRoot())
        assertTrue(!before.contentEquals(after))
    }

    private fun startupModel(active: Boolean, stopping: Boolean, attempt: DesktopConnectProgress) = model(
        otherSessionActive = active,
        otherSessionLabel = if (active) "Auto" else null,
        otherSessionState = when {
            !active -> DesktopVpnController.State.STOPPED
            stopping -> DesktopVpnController.State.STOPPING
            else -> DesktopVpnController.State.STARTING
        },
        progress = attempt.takeIf { active },
    )

    private data class RetryScenario(
        val connectionState: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        val manualEngineId: String? = null,
        val cleanupComplete: Boolean = false,
    )

    private fun model(
        otherSessionActive: Boolean = false,
        otherSessionLabel: String? = null,
        otherSessionState: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        otherSessionOperationPending: Boolean = false,
        switching: Boolean = false,
        retry: RetryScenario = RetryScenario(),
        progress: DesktopConnectProgress? = null,
        engineOrder: List<String> = emptyList(),
        ipMetadata: DesktopConnectionIpMetadata? = null,
        access: DesktopHomeAccess = DesktopHomeAccess.Standard,
        liveTraffic: DesktopLiveTraffic = DesktopLiveTraffic.EMPTY,
    ) = DesktopHomePageModel(
        profileError = null,
        session = DesktopHomePageSession(
            connection = DesktopHomePageConnection(
                snapshot = SingboxDesktopConnection.Snapshot(
                    state = retry.connectionState,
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
                active = otherSessionActive,
                label = otherSessionLabel,
                state = otherSessionState,
                operationPending = otherSessionOperationPending,
            ),
            liveTraffic = liveTraffic,
            access = access,
            switching = switching,
            switchingFrom = "WARP".takeIf { switching },
        ),
        controls = DesktopHomePageControls(
            manualEngineId = retry.manualEngineId,
            engineAutoPriority = engineOrder,
            selectedEngineAvailable = true,
            selectedEngineSupported = false,
        ),
        autoConnectAtLaunch = false,
        showCancelConnect = progress != null,
        progress = progress,
        failureCleanupComplete = retry.cleanupComplete,
    )

    private fun actions(
        onConnect: () -> Unit = {},
        onCancel: () -> Unit = {},
        onRefresh: () -> Unit = {},
    ) = DesktopHomePageActions(
        onAutoConnectHandled = {},
        onAutoConnectUnavailable = {},
        onManualEngineSelect = { true },
        onCancelConnect = onCancel,
        onConnect = onConnect,
        onDisconnect = {},
        onDisconnectOther = {},
        onOpenManualEngineSettings = {},
        onRefreshIp = onRefresh,
    )
}
