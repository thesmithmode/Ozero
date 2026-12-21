package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomeErrorCardTest {
    @Test
    fun `home error stays dismissible without moving primary controls`() = runComposeUiTest {
        val error = mutableStateOf<String?>(null)
        val fixture = HomeErrorPageFixture(
            manualEngineId = "WARP",
            engineAutoPriority = listOf("WARP", "BYEDPI", "SINGBOX"),
            supportedEngineIds = setOf("WARP", "BYEDPI", "SINGBOX"),
        )
        setContent { HomeErrorPage(fixture.copy(profileError = error.value)) }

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
    fun `dismissal survives leaving and returning to Home`() = runComposeUiTest {
        val home = mutableStateOf(true)
        setContent {
            val visibility = remember { HomeErrorVisibility() }
            if (home.value) {
                HomeErrorPage(HomeErrorPageFixture(profileError = "Connection error"), errorVisibility = visibility)
            }
        }

        onNodeWithText("Скрыть").performClick()
        runOnIdle { home.value = false }
        runOnIdle { home.value = true }
        onNodeWithText("Connection error").assertDoesNotExist()
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithText("Connection error").assertExists()
    }

    @Test
    fun `retry shows the same error without an intermediate recomposition`() = runComposeUiTest {
        val error = mutableStateOf<String?>("WARP failed")
        val unrelated = mutableStateOf(false)
        var attempts = 0
        setContent {
            HomeErrorPage(
                HomeErrorPageFixture(
                    profileError = error.value,
                    manualEngineId = if (unrelated.value) "WARP" else null,
                ),
                onConnect = {
                    attempts++
                    error.value = null
                    error.value = "WARP failed"
                },
            )
        }

        onNodeWithText("Скрыть").performClick()
        runOnIdle { unrelated.value = true }
        onNodeWithText("WARP failed").assertDoesNotExist()
        onNodeWithContentDescription("Подключить VPN").performClick()
        waitForIdle()
        assertEquals(1, attempts)
        onNodeWithText("WARP failed").assertExists()
        onNodeWithText("Скрыть").performClick()
        onNodeWithContentDescription("Подключить VPN").performClick()
        waitForIdle()
        assertEquals(2, attempts)
        onNodeWithText("WARP failed").assertExists()
    }

    @Test
    fun `home explains why no engine can connect instead of a silent power button`() = runComposeUiTest {
        val reason = "Не найден сетевой помощник Ozero"
        setContent { HomeErrorPage(HomeErrorPageFixture(unavailableReason = reason)) }
        onNodeWithText(reason).assertExists()
    }

    @Test
    fun `profile errors take precedence over the idle availability reason`() = runComposeUiTest {
        setContent {
            HomeErrorPage(HomeErrorPageFixture(profileError = "Profile error", unavailableReason = "helper missing"))
        }
        onNodeWithText("Profile error").assertExists()
        onNodeWithText("helper missing").assertDoesNotExist()
    }

    @Test
    fun `resolved dismissed error is shown again while another error remains`() = runComposeUiTest {
        val firstError = mutableStateOf<String?>("Profile error")
        val secondError = mutableStateOf<String?>("Connection error")
        setContent {
            HomeErrorPage(
                HomeErrorPageFixture(
                    profileError = firstError.value,
                    connectionError = secondError.value,
                ),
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
        mainClock.autoAdvance = false
        val error = mutableStateOf<String?>(null)
        val homeScrollState = ScrollState(0)
        val errorDetailsListState = LazyListState()
        val longError = (1..48).joinToString("\n") { "Ошибка протокола $it требует настройки." }
        val fixture = HomeErrorPageFixture(
            manualEngineId = "WARP",
            engineAutoPriority = listOf("WARP", "BYEDPI", "SINGBOX"),
            supportedEngineIds = setOf("WARP", "BYEDPI", "SINGBOX"),
            width = 320.dp,
            height = 480.dp,
        )
        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.8f)) {
                HomeErrorPage(
                    fixture.copy(profileError = error.value),
                    homeScrollState,
                    errorDetailsListState,
                )
            }
        }

        val power = onNodeWithContentDescription("Подключить VPN")
        scrollToVisible(homeScrollState, power)
        val powerTop = power.fetchSemanticsNode().boundsInRoot.top

        error.value = longError
        mainClock.advanceTimeBy(16)
        waitForIdle()

        scrollToVisible(homeScrollState, power)
        assertEquals(powerTop, power.fetchSemanticsNode().boundsInRoot.top, 0.1f)
        val errorSlot = onNodeWithTag(HOME_ERROR_SLOT_TEST_TAG)
        scrollToVisible(homeScrollState, errorSlot)
        errorSlot.assertIsDisplayed()
        onNodeWithText("Подробнее").assertIsDisplayed().performClick()
        val errorDetails = onNodeWithTag(HOME_ERROR_DETAILS_TEST_TAG)
        errorDetails.assertExists()
        runOnIdle { errorDetailsListState.dispatchRawDelta(80f) }
        assertTrue(
            errorDetailsListState.firstVisibleItemIndex > 0 || errorDetailsListState.firstVisibleItemScrollOffset > 0,
        )
        longError.lines().forEachIndexed { index, line ->
            scrollToItem(errorDetailsListState, index)
            onNodeWithText(line).assertExists()
        }
        onNodeWithText("Закрыть").assertIsDisplayed().performClick()
        onNodeWithText("Скрыть").assertIsDisplayed().performClick()
        onNodeWithText(longError).assertDoesNotExist()
    }
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.scrollToVisible(
    scrollState: ScrollState,
    node: androidx.compose.ui.test.SemanticsNodeInteraction,
) {
    repeat(40) {
        if (runCatching { node.assertIsDisplayed() }.isSuccess) return
        runOnIdle { scrollState.dispatchRawDelta(80f) }
        mainClock.advanceTimeBy(16)
    }
    node.assertIsDisplayed()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.scrollToItem(listState: LazyListState, index: Int) {
    repeat(200) {
        val visibleItems = listState.layoutInfo.visibleItemsInfo
        if (visibleItems.any { it.index == index }) return
        val delta = if ((visibleItems.lastOrNull()?.index ?: -1) < index) 30f else -30f
        runOnIdle { listState.dispatchRawDelta(delta) }
        mainClock.advanceTimeBy(16)
    }
    error("LazyListState did not reach item $index")
}

private data class HomeErrorPageFixture(
    val profileError: String? = null,
    val connectionError: String? = null,
    val manualEngineId: String? = null,
    val engineAutoPriority: List<String> = listOf("WARP", "SINGBOX"),
    val supportedEngineIds: Set<String> = emptySet(),
    val unavailableReason: String? = null,
    val width: Dp = 460.dp,
    val height: Dp = 800.dp,
)

@Composable
private fun HomeErrorPage(
    fixture: HomeErrorPageFixture,
    homeScrollState: ScrollState = ScrollState(0),
    errorDetailsListState: LazyListState = LazyListState(),
    onConnect: () -> Unit = {},
    errorVisibility: HomeErrorVisibility = remember { HomeErrorVisibility() },
) {
    Box(Modifier.size(fixture.width, fixture.height)) {
        OzeroDesktopTheme {
            HomePage(
                homeScrollState = homeScrollState,
                errorDetailsListState = errorDetailsListState,
                errorVisibility = errorVisibility,
                model = DesktopHomePageModel(
                    profileError = fixture.profileError,
                    session = DesktopHomePageSession(
                        connection = DesktopHomePageConnection(
                            snapshot = SingboxDesktopConnection.Snapshot(
                                state = DesktopVpnController.State.STOPPED,
                                operationPending = false,
                                disconnecting = false,
                                errorMessage = fixture.connectionError,
                            ),
                            activeProxyEndpoint = null,
                            ipMetadata = null,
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
                        manualEngineId = fixture.manualEngineId,
                        engineAutoPriority = fixture.engineAutoPriority,
                        supportedEngineIds = fixture.supportedEngineIds,
                        selectedEngineAvailable = true,
                        selectedEngineSupported = false,
                        engineIdsNeedingConfiguration = emptySet(),
                        showSwitchEngine = false,
                        unavailableReason = fixture.unavailableReason,
                    ),
                    autoConnectAtLaunch = false,
                    showCancelConnect = false,
                ),
                actions = DesktopHomePageActions(
                    onAutoConnectHandled = {},
                    onAutoConnectUnavailable = {},
                    onManualEngineSelect = { true },
                    onCancelConnect = {},
                    onConnect = onConnect,
                    onDisconnect = {},
                    onDisconnectOther = {},
                    onOpenManualEngineSettings = {},
                ),
            )
        }
    }
}
