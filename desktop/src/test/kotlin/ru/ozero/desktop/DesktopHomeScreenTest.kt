package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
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
@Suppress("LargeClass")
class DesktopHomeScreenTest {
    private var unconfiguredEngineFixture = UnconfiguredEngineFixture()
    private val access = mutableStateOf(DesktopHomeAccess.Standard)

    private data class UnconfiguredEngineFixture(
        val supported: Boolean = false,
        val engineIdsNeedingConfiguration: Set<String> = emptySet(),
        val selectionAccepted: Boolean = true,
        val onOpenSettings: (String) -> Unit = {},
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
        onNodeWithText("ByeDPI · без внешнего VPN").assertIsDisplayed()
        onNodeWithText("Подключено").assertDoesNotExist()
        onNodeWithContentDescription("Отключить VPN").assertDoesNotExist()
        onNodeWithContentDescription("Остановить ByeDPI").assertIsEnabled().performClick()
        assertEquals(listOf("stop"), actions)
    }

    @Test
    fun `compact expert home keeps power and engine controls visible from the top`() = runComposeUiTest {
        setContent { home(compact = true, appMode = DesktopAppMode.EXPERT) }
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
                        home(state = state.value, compact = true, appMode = DesktopAppMode.EXPERT)
                    }
                    OzeroDesktopTheme { DesktopDock(DesktopAppMode.EXPERT, DesktopTab.Home) {} }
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
    fun `compact connected home fits the chart totals and engine controls above the dock`() = runComposeUiTest {
        setContent { homeWithIpMetadata(DesktopConnectionIpMetadata("singbox", null), compactExpert = true) }
        val power = onNodeWithContentDescription("Отключить VPN").getUnclippedBoundsInRoot()
        val chart = onNodeWithTag("desktop_traffic_chart").getUnclippedBoundsInRoot()
        val periods = onNodeWithTag("desktop_traffic_periods").getUnclippedBoundsInRoot()
        val engines = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).getUnclippedBoundsInRoot()
        val scrollbar = onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).getUnclippedBoundsInRoot()
        val dock = onNodeWithTag("bottom_dock").getUnclippedBoundsInRoot()
        assertTrue(power.bottom - power.top >= 96.dp)
        assertTrue(power.bottom <= onNodeWithText("Выходной узел").getUnclippedBoundsInRoot().top)
        assertTrue(chart.bottom - chart.top >= 96.dp && chart.bottom <= periods.top)
        for (text in listOf("↓ 1.0 MB", "↑ 2.0 KB")) {
            val total = onNodeWithText(text).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(total.top >= periods.bottom && total.bottom <= engines.top)
        }
        assertTrue(engines.bottom <= scrollbar.top && scrollbar.bottom <= dock.top)
        assertTrue(dock.bottom <= 640.dp)
    }

    @Test
    fun `compact simple home balances space around the idle controls`() = runComposeUiTest {
        setContent { home(compact = true) }
        val state = onNodeWithText("Отключено").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val power = onNodeWithContentDescription("Подключить VPN").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(state.top > state.height)
        assertTrue(state.bottom <= power.top)
    }

    @Test
    fun `IP metadata failure is shown without a claim about tunnel traffic`() = runComposeUiTest {
        setContent {
            homeWithIpMetadata(DesktopConnectionIpMetadata("singbox", null))
        }

        onNodeWithText("SINGBOX").assertIsDisplayed()
        onNodeWithText("IP не определён").assertExists()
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
    fun `invalid country code is shown unchanged and absent location stays hidden`() = runComposeUiTest {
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
        onNodeWithText("a1").assertIsDisplayed()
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
        onNodeWithText("SINGBOX · проверка подключения…").assertIsDisplayed()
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
                    appMode = DesktopAppMode.EXPERT,
                    profileError = "Profile problem",
                    errorMessage = "Connection problem",
                    warpErrorMessage = "WARP problem",
                    showSwitchEngine = true,
                    onConnect = { actions += "switch" },
                )
            }

            onNodeWithText("Переключить движок").assertIsDisplayed().performClick()
            onNodeWithText("Подробнее (3)").assertIsDisplayed().performClick()
            onNodeWithText("Сообщение об ошибке").assertIsDisplayed()
            // Detail rows live in a LazyColumn inside AlertDialog; inspect their semantics directly
            // instead of requiring every row to be laid out in the visible viewport at once. The
            // first matching text is also present on the card behind the dialog, so select its
            // second semantics match, which belongs to the dialog row.
            onAllNodesWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertCountEquals(3)
            onAllNodesWithText("Profile problem", useUnmergedTree = true)[1].assertExists()
            onNodeWithText("Connection problem", useUnmergedTree = true).assertExists()
            onNodeWithText("WARP problem", useUnmergedTree = true).assertExists()
            onNodeWithText("Закрыть").performClick()

            onNodeWithText("Скрыть").performClick()
            onNodeWithText("Connection problem").assertIsDisplayed()
            onNodeWithText("Подробнее (2)").assertIsDisplayed()
            assertEquals(listOf("disconnect-other", "switch"), actions)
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
    fun `suppression follows the selection and expires after all original errors resolve`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("WARP")
        val profile = mutableStateOf<String?>("Profile error")
        val connection = mutableStateOf<String?>("Connection error")
        setContent {
            home(
                appMode = DesktopAppMode.EXPERT,
                manualEngineId = selected.value,
                engineAutoPriority = listOf("WARP", "BYEDPI"),
                platformSupportedEngineIds = setOf("WARP", "BYEDPI"),
                profileError = profile.value,
                errorMessage = connection.value,
                onManualEngineSelect = { selected.value = it },
            )
        }

        onNodeWithText("Подробнее (2)").assertExists()
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI").performScrollTo().performClick()
        onNodeWithText("Скрыть").assertDoesNotExist()
        runOnIdle { selected.value = "WARP" }
        onNodeWithText("Подробнее (2)").assertExists()
        runOnIdle {
            selected.value = "BYEDPI"
            profile.value = "New error"
        }
        onNodeWithText("Подробнее").assertExists()
        onNodeWithText("New error").assertExists()
        runOnIdle { connection.value = null }
        waitForIdle()
        runOnIdle { connection.value = "Connection error" }
        onNodeWithText("Подробнее (2)").assertExists()
        onNodeWithText("Скрыть").performScrollTo().performClick()
        onNodeWithText("Connection error").assertExists()
    }

    @Test
    fun `expert engine chips stay actionable and unsupported selections open their explanation`() = runComposeUiTest {
        var selectedEngine: String? = "WARP"
        val openedSettings = mutableListOf<String>()
        unconfiguredEngineFixture = UnconfiguredEngineFixture(onOpenSettings = openedSettings::add)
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
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}URNETWORK")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals("BYEDPI", selectedEngine)
        assertEquals(listOf("URNETWORK"), openedSettings)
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
    fun `expert home routes the unavailable gfVPN chip to its explanation without selecting it`() =
        runComposeUiTest {
            var selectedEngine: String? = "WARP"
            val openedSettings = mutableListOf<String>()
            unconfiguredEngineFixture = UnconfiguredEngineFixture(onOpenSettings = openedSettings::add)
            setContent {
                home(
                    state = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                    appMode = DesktopAppMode.EXPERT,
                    manualEngineId = selectedEngine,
                    engineAutoPriority = listOf("WARP", "SINGBOX"),
                    platformSupportedEngineIds = setOf("WARP"),
                    onManualEngineSelect = { selectedEngine = it },
                )
            }

            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo()
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()
            assertEquals("WARP", selectedEngine)
            assertEquals(listOf("GFVPN"), openedSettings)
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
                onConnect = { events += "connect-${current.generation}" },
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

        val confirmed = "Opera · Интернет проверен при запуске"
        val unconfirmed = "Opera · Доступ в интернет не подтверждён"
        listOf(
            Triple(DesktopHomeAccess.Standard, "Подключено", "Opera"),
            Triple(DesktopHomeAccess.Checking, "Проверка подключения…", "Opera"),
            Triple(DesktopHomeAccess.Confirmed, "Подключено", confirmed),
            Triple(DesktopHomeAccess.Unconfirmed, "Маршрут активен", unconfirmed),
            Triple(DesktopHomeAccess.Failed, "Ошибка", "Opera"),
            Triple(DesktopHomeAccess.Standard, "Подключено", "Opera"),
        ).forEach { (state, title, description) ->
            runOnIdle { access.value = state }
            waitForIdle()
            onNodeWithText(title).assertIsDisplayed()
            onNodeWithText(description).assertIsDisplayed()
            if (description != confirmed) onNodeWithText(confirmed).assertDoesNotExist()
            if (description != unconfirmed) onNodeWithText(unconfirmed).assertDoesNotExist()
            onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()
        }
        assertEquals(6, stops)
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
    fun `details preserve the opened snapshot while dismissals track distinct current messages`() = runComposeUiTest {
        val profile = mutableStateOf<String?>("Profile\nSecond line")
        val connection = mutableStateOf<String?>("Connection")
        val warp = mutableStateOf<String?>("Peer")
        setContent {
            home(profileError = profile.value, errorMessage = connection.value, warpErrorMessage = warp.value)
        }

        onNodeWithText("Подробнее (3)").performScrollTo().performClick()
        onAllNodesWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertCountEquals(4)
        onNodeWithText("Second line").assertIsDisplayed()
        runOnIdle {
            profile.value = null
            warp.value = "Connection"
        }
        onNodeWithText("Peer").assertIsDisplayed()
        onNodeWithText("Закрыть").performClick()
        onNodeWithTag(HOME_ERROR_DETAILS_TEST_TAG).assertDoesNotExist()
        onNodeWithText("Подробнее").performScrollTo().performClick()
        onAllNodesWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertCountEquals(1)
        onNodeWithTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG).assertTextEquals("Connection")
        onNodeWithText("Закрыть").performClick()
        onNodeWithText("Скрыть").performScrollTo().performClick()
        onNodeWithText("Connection").assertDoesNotExist()
        runOnIdle { connection.value = "Retry" }
        onNodeWithText("Retry").assertExists()
        onNodeWithText("Connection").assertDoesNotExist()
        runOnIdle { warp.value = null }
        waitForIdle()
        runOnIdle { profile.value = "Connection" }
        onNodeWithText("Подробнее (2)").assertExists()
        onNodeWithText("Скрыть").performScrollTo().performClick()
        onNodeWithText("Retry").assertExists()
        onNodeWithText("Подробнее").assertExists()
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
    private fun homeWithIpMetadata(ipMetadata: DesktopConnectionIpMetadata, compactExpert: Boolean = false) {
        val mode = if (compactExpert) DesktopAppMode.EXPERT else DesktopAppMode.SIMPLE
        Column(Modifier.size(if (compactExpert) 340.dp else 460.dp, if (compactExpert) 640.dp else 800.dp)) {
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
                            appMode = mode,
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
                if (compactExpert) DesktopDock(mode, DesktopTab.Home) {}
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
        appMode: DesktopAppMode = DesktopAppMode.SIMPLE,
        manualEngineId: String? = null,
        engineAutoPriority: List<String> = listOf("WARP", "SINGBOX"),
        platformSupportedEngineIds: Set<String> = emptySet(),
        selectedEngineAvailable: Boolean = true,
        autoConnectAtLaunch: Boolean = false,
        showCancelConnect: Boolean = false,
        compact: Boolean = false,
        showSwitchEngine: Boolean = false,
        otherSessionActive: Boolean = false,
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
        onDisconnectOther: () -> Unit = {},
    ) {
        Box(Modifier.size(if (compact) 340.dp else 460.dp, 800.dp)) {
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
                                active = otherSessionActive,
                                label = otherSessionLabel,
                                state = otherSessionState,
                                operationPending = otherSessionOperationPending,
                            ),
                            access = access.value,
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
                            showSwitchEngine = showSwitchEngine,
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
                        onDisconnectOther = onDisconnectOther,
                        onOpenManualEngineSettings = unconfiguredEngineFixture.onOpenSettings,
                    ),
                )
            }
        }
    }
}
