package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomeScreenTest {
    private var unconfiguredEngineFixture = UnconfiguredEngineFixture()
    private var homeWindowFixture = HomeWindowFixture()

    private data class UnconfiguredEngineFixture(
        val supported: Boolean = false,
        val engineIdsNeedingConfiguration: Set<String> = emptySet(),
        val selectionAccepted: Boolean = true,
        val onOpenSettings: (String) -> Unit = {},
    )

    private data class HomeWindowFixture(
        val width: Dp = 460.dp,
        val height: Dp = 800.dp,
        val fontScale: Float = 1f,
    )

    @Test
    fun `IP metadata failure is shown without a claim about tunnel traffic`() = runComposeUiTest {
        setContent {
            homeWithIpMetadata(DesktopConnectionIpMetadata("singbox", null))
        }

        onNodeWithText("IP не определён").assertExists()
        onNodeWithText("IP-адрес").assertExists()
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
    fun `supported unconfigured engine keeps power clickable and exposes its settings action`() = runComposeUiTest {
        var connectCount = 0
        var settingsCount = 0
        val singboxSetupMessage = "Импортируйте или выберите профиль " + "Sing-box в его настройках."
        val setupMessage = mutableStateOf<String?>(null)
        unconfiguredEngineFixture = UnconfiguredEngineFixture(
            supported = true,
            engineIdsNeedingConfiguration = setOf(DesktopEngineOption.SINGBOX.name),
            onOpenSettings = { settingsCount++ },
        )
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
        onNodeWithText("Подробнее").assertIsDisplayed().performClick()
        onNodeWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertTextEquals(singboxSetupMessage)
        onNodeWithText("Закрыть").assertIsDisplayed().performClick()
        onNodeWithText("Открыть настройки движка").assertIsEnabled().performClick()

        assertEquals(1, connectCount)
        assertEquals(1, settingsCount)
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
        onNodeWithText("Connection failed").assertIsDisplayed()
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
        onNodeWithText("sing-box · проверка подключения…").assertIsDisplayed()
        onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()

        assertEquals(1, disconnectCount)
    }

    @Test
    fun `active WARP home announces profile and confirmed peer through accessible status`() = runComposeUiTest {
        setContent {
            home(
                otherSessionLabel = "WARP",
                otherSessionState = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                warpState = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                warpProfileName = "Travel",
                peerHandshakeConfirmed = true,
            )
        }

        onNodeWithText("WARP · Travel · Узел отвечает").assertIsDisplayed()
        onNodeWithContentDescription("Состояние WARP: WARP · Travel · Узел отвечает").assertIsDisplayed()
    }

    @Test
    fun `WARP peer status is omitted when another engine is active`() = runComposeUiTest {
        setContent {
            home(
                otherSessionLabel = "FPTN",
                otherSessionState = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                warpState = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                warpProfileName = "Travel",
            )
        }

        onAllNodesWithText("WARP · Travel · Узел отвечает").assertCountEquals(0)
    }

    @Test
    fun `active WARP without peer confirmation reports pending response`() = runComposeUiTest {
        setContent {
            home(
                otherSessionLabel = "WARP",
                otherSessionState = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                warpState = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                warpProfileName = "Travel",
            )
        }

        onNodeWithText("WARP · Travel · Ожидание ответа узла").assertIsDisplayed()
    }

    @Test
    fun `active WARP shows received and sent totals when desktop counters are available`() = runComposeUiTest {
        setContent {
            home(
                otherSessionLabel = "WARP",
                otherSessionState = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                warpState = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                warpProfileName = "Travel",
                peerHandshakeConfirmed = true,
                receivedBytes = 1536,
                sentBytes = 2048,
            )
        }

        onNodeWithText("WARP · Travel · Узел отвечает · ↓ 1.5 KB · ↑ 2.0 KB").assertIsDisplayed()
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
        onNodeWithText("WARP").assertIsDisplayed()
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
        onNodeWithText("WARP").assertIsDisplayed()
    }

    @Test
    fun `home deduplicates matching errors and clears stale engine error after selection`() = runComposeUiTest {
        val selectedEngine = mutableStateOf<String?>("WARP")
        setContent {
            home(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = selectedEngine.value,
                engineAutoPriority = listOf("WARP", "BYEDPI", "SINGBOX"),
                platformSupportedEngineIds = setOf("WARP", "BYEDPI", "SINGBOX"),
                profileError = "WARP handshake failed",
                warpErrorMessage = "WARP handshake failed",
                onManualEngineSelect = { selectedEngine.value = it },
            )
        }

        onAllNodesWithText("WARP handshake failed").assertCountEquals(1)
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI").performScrollTo()
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI")
            .assertIsDisplayed()
            .performClick()
        onAllNodesWithText("WARP handshake failed").assertCountEquals(0)
    }

    @Test
    fun `home error stays dismissible without moving primary controls`() = runComposeUiTest {
        val error = mutableStateOf<String?>(null)
        setContent {
            home(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = "WARP",
                engineAutoPriority = listOf("WARP", "BYEDPI", "SINGBOX"),
                platformSupportedEngineIds = setOf("WARP", "BYEDPI", "SINGBOX"),
                profileError = error.value,
            )
        }

        val power = onNodeWithContentDescription("Подключить VPN")
        val chip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP")
        val powerTop = power.fetchSemanticsNode().boundsInRoot.top
        val chipTop = chip.fetchSemanticsNode().boundsInRoot.top
        val errorMessage = "Нет настроенного протокола. Настройте WARP, Opera, MASQUE или другой протокол."

        error.value = errorMessage
        waitForIdle()

        assertEquals(powerTop, power.fetchSemanticsNode().boundsInRoot.top, 0.1f)
        assertEquals(chipTop, chip.fetchSemanticsNode().boundsInRoot.top, 0.1f)
        onNodeWithText(errorMessage).assertExists()
        onNodeWithText("Скрыть").assertIsDisplayed().performClick()
        onNodeWithText(errorMessage).assertDoesNotExist()
    }

    @Test
    fun `resolved dismissed error is shown again while another error remains`() = runComposeUiTest {
        val firstError = mutableStateOf<String?>("Profile error")
        val secondError = mutableStateOf<String?>("Connection error")
        setContent {
            home(
                profileError = firstError.value,
                errorMessage = secondError.value,
            )
        }

        onAllNodesWithText("Скрыть")[0].performClick()
        onNodeWithText("Profile error").assertDoesNotExist()
        onNodeWithText("Connection error").assertExists()

        firstError.value = null
        waitForIdle()
        firstError.value = "Profile error"
        waitForIdle()

        onNodeWithText("Profile error").assertExists()
    }

    @Test
    fun `compact home scrolls to the power control and long error at large text scale`() = runComposeUiTest {
        val error = mutableStateOf<String?>(null)
        val longError = (1..48).joinToString("\n") { "Ошибка протокола $it требует настройки." }
        homeWindowFixture = HomeWindowFixture(width = 320.dp, height = 480.dp, fontScale = 1.8f)
        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, homeWindowFixture.fontScale),
            ) {
                home(
                    appMode = DesktopAppMode.EXPERT,
                    manualEngineId = "WARP",
                    engineAutoPriority = listOf("WARP", "BYEDPI", "SINGBOX"),
                    platformSupportedEngineIds = setOf("WARP", "BYEDPI", "SINGBOX"),
                    profileError = error.value,
                )
            }
        }

        val power = onNodeWithContentDescription("Подключить VPN")
        power.performScrollTo().assertIsDisplayed()
        val powerTop = power.fetchSemanticsNode().boundsInRoot.top

        error.value = longError
        waitForIdle()

        power.performScrollTo().assertIsDisplayed()
        assertEquals(powerTop, power.fetchSemanticsNode().boundsInRoot.top, 0.1f)
        onNodeWithTag(HOME_ERROR_SLOT_TEST_TAG).performScrollTo().assertIsDisplayed()
        onNodeWithText("Подробнее").assertIsDisplayed().performClick()
        val errorDetails = onNodeWithTag(HOME_ERROR_DETAILS_TEST_TAG)
        errorDetails.assertExists()
        val scrollBefore = errorDetails.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        val maxScroll = errorDetails.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue(maxScroll > 0f)
        errorDetails.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 80f) }
        val scrollAfter = errorDetails.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue(scrollAfter > scrollBefore)
        longError.lines().forEach { line ->
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText(line))
            onNodeWithText(line).assertExists()
        }
        onNodeWithText("Закрыть").assertIsDisplayed().performClick()
        onNodeWithText("Скрыть").assertIsDisplayed().performClick()
        onNodeWithText(longError).assertDoesNotExist()
    }

    @Test
    fun `expert engine chips enable only supported engines and report selection`() = runComposeUiTest {
        var selectedEngine: String? = "WARP"
        setContent {
            home(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = selectedEngine,
                engineAutoPriority = listOf("BYEDPI", "WARP", "SINGBOX", "URNETWORK"),
                platformSupportedEngineIds = setOf("BYEDPI", "WARP", "SINGBOX"),
                onManualEngineSelect = { selectedEngine = it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI").performScrollTo()
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertEquals("BYEDPI", selectedEngine)
        onNodeWithText("URnetwork").assertIsNotEnabled()
        onNodeWithText("Авто").performClick()

        assertEquals(null, selectedEngine)
    }

    @Test
    fun `manual chips outside Auto stay enabled and unconfigured ones open their own settings after selection`() =
        runComposeUiTest {
            val events = mutableListOf<String>()
            unconfiguredEngineFixture = UnconfiguredEngineFixture(
                engineIdsNeedingConfiguration = setOf("OPERA", "MASQUE", "MASTERDNS", "FPTN"),
                onOpenSettings = { events += "settings:$it" },
            )
            setContent {
                home(
                    appMode = DesktopAppMode.EXPERT,
                    manualEngineId = "WARP",
                    engineAutoPriority = listOf("WARP"),
                    platformSupportedEngineIds = setOf("WARP", "OPERA", "MASQUE", "MASTERDNS", "FPTN", "SINGBOX"),
                    onManualEngineSelect = { events += "select:$it" },
                )
            }

            for (id in listOf("OPERA", "MASQUE", "MASTERDNS", "FPTN", "SINGBOX")) {
                onNodeWithTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$id")
                    .performScrollTo()
                    .assertIsEnabled()
                    .performClick()
            }

            assertEquals(
                listOf(
                    "select:OPERA", "settings:OPERA",
                    "select:MASQUE", "settings:MASQUE",
                    "select:MASTERDNS", "settings:MASTERDNS",
                    "select:FPTN", "settings:FPTN",
                    "select:SINGBOX",
                ),
                events,
            )
        }

    @Test
    fun `opening setup from a chip does not switch or disconnect the active session`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("SINGBOX")
        val actions = mutableListOf<String>()
        unconfiguredEngineFixture = UnconfiguredEngineFixture(
            engineIdsNeedingConfiguration = setOf("OPERA"),
            onOpenSettings = { actions += "settings:$it" },
        )
        setContent {
            home(
                state = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = selected.value,
                platformSupportedEngineIds = setOf("SINGBOX", "OPERA"),
                selectedEngineAvailable = selected.value == "SINGBOX",
                onManualEngineSelect = { selected.value = it },
                onConnect = { actions += "connect" },
                onDisconnect = { actions += "disconnect" },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA").performScrollTo().performClick()

        onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
        assertEquals("OPERA", selected.value)
        assertEquals(listOf("settings:OPERA"), actions)
    }

    @Test
    fun `a failed manual selection does not open setup`() = runComposeUiTest {
        val requestedSelections = mutableListOf<String?>()
        val openedSettings = mutableListOf<String>()
        unconfiguredEngineFixture = UnconfiguredEngineFixture(
            engineIdsNeedingConfiguration = setOf("OPERA"),
            selectionAccepted = false,
            onOpenSettings = { openedSettings += it },
        )
        setContent {
            home(
                appMode = DesktopAppMode.EXPERT,
                platformSupportedEngineIds = setOf("OPERA"),
                onManualEngineSelect = { requestedSelections += it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA").performScrollTo().performClick()

        assertEquals(listOf("OPERA"), requestedSelections)
        assertEquals(emptyList<String>(), openedSettings)
    }

    @Test
    fun `ordinary wheel reaches the last engine in a 460 dp window`() = runComposeUiTest {
        val engineIds = DesktopEngineOption.entries.map { it.name }
        setContent {
            home(appMode = DesktopAppMode.EXPERT, engineAutoPriority = engineIds)
        }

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
            home(appMode = DesktopAppMode.EXPERT, engineAutoPriority = engineIds)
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
    fun `expert home keeps the Android gfVPN engine visible while desktop runtime is unavailable`() =
        runComposeUiTest {
            setContent {
                home(
                    appMode = DesktopAppMode.EXPERT,
                    engineAutoPriority = listOf("WARP", "SINGBOX"),
                )
            }

            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo()
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN")
                .assertIsDisplayed()
                .assertIsNotEnabled()
            // As on Android, home shows no explanatory paragraphs; the reason lives in the engine settings page.
            onAllNodesWithText("gfVPN сейчас доступен только на Android", substring = true).assertCountEquals(0)
            onAllNodesWithText("Импортировать JSON-профиль").assertCountEquals(0)
            onAllNodesWithText("Настроить WARP").assertCountEquals(0)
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
                onConnect = { connectCount++ },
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
                onConnect = { connectCount++ },
            )
        }

        mainClock.advanceTimeBy(10_001)
        waitForIdle()

        assertEquals(1, handledCount)
        assertEquals(0, connectCount)
        assertEquals(1, unavailableCount)
    }

    @Composable
    private fun homeWithIpMetadata(ipMetadata: DesktopConnectionIpMetadata) {
        Box(Modifier.size(460.dp, 800.dp)) {
            OzeroDesktopTheme {
                HomePage(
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
                            liveTraffic = DesktopLiveTraffic.EMPTY,
                        ),
                        controls = DesktopHomePageControls(
                            appMode = DesktopAppMode.SIMPLE,
                            manualEngineId = null,
                            engineAutoPriority = listOf("WARP", "SINGBOX"),
                            supportedEngineIds = emptySet(),
                            selectedEngineAvailable = true,
                            selectedEngineSupported = false,
                            engineIdsNeedingConfiguration = emptySet(),
                            showSwitchEngine = false,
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
                )
            }
        }
    }

    @Composable
    private fun home(
        state: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        operationPending: Boolean = false,
        errorMessage: String? = null,
        profileError: String? = null,
        warpErrorMessage: String? = null,
        appMode: DesktopAppMode = DesktopAppMode.SIMPLE,
        manualEngineId: String? = null,
        engineAutoPriority: List<String> = listOf("WARP", "SINGBOX"),
        platformSupportedEngineIds: Set<String> = emptySet(),
        selectedEngineAvailable: Boolean = true,
        autoConnectAtLaunch: Boolean = false,
        showCancelConnect: Boolean = false,
        otherSessionLabel: String? = null,
        otherSessionState: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        otherSessionOperationPending: Boolean = false,
        warpState: DesktopWarpConnection.State = DesktopWarpConnection.State.STOPPED,
        warpProfileName: String? = null,
        peerHandshakeConfirmed: Boolean = false,
        receivedBytes: Long? = null,
        sentBytes: Long? = null,
        onAutoConnectHandled: () -> Unit = {},
        onAutoConnectUnavailable: () -> Unit = {},
        onManualEngineSelect: (String?) -> Unit = {},
        onConnect: () -> Unit = {},
        onDisconnect: () -> Unit = {},
        onCancelConnect: () -> Unit = {},
    ) {
        Box(Modifier.size(homeWindowFixture.width, homeWindowFixture.height)) {
            OzeroDesktopTheme {
                HomePage(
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
                                peerHandshakeConfirmed = peerHandshakeConfirmed,
                                receivedBytes = receivedBytes,
                                sentBytes = sentBytes,
                            ),
                            otherSession = DesktopHomeOtherSession(
                                active = false,
                                label = otherSessionLabel,
                                state = otherSessionState,
                                operationPending = otherSessionOperationPending,
                            ),
                            liveTraffic = DesktopLiveTraffic.EMPTY,
                        ),
                        controls = DesktopHomePageControls(
                            appMode = appMode,
                            manualEngineId = manualEngineId,
                            engineAutoPriority = engineAutoPriority,
                            supportedEngineIds = platformSupportedEngineIds,
                            selectedEngineAvailable = selectedEngineAvailable,
                            selectedEngineSupported = unconfiguredEngineFixture.supported,
                            engineIdsNeedingConfiguration = unconfiguredEngineFixture.engineIdsNeedingConfiguration,
                            showSwitchEngine = false,
                        ),
                        autoConnectAtLaunch = autoConnectAtLaunch,
                        showCancelConnect = showCancelConnect,
                    ),
                    actions = DesktopHomePageActions(
                        onAutoConnectHandled = onAutoConnectHandled,
                        onAutoConnectUnavailable = onAutoConnectUnavailable,
                        onManualEngineSelect = {
                            onManualEngineSelect(it)
                            unconfiguredEngineFixture.selectionAccepted
                        },
                        onCancelConnect = onCancelConnect,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                        onDisconnectOther = {},
                        onOpenManualEngineSettings = unconfiguredEngineFixture.onOpenSettings,
                    ),
                )
            }
        }
    }
}
