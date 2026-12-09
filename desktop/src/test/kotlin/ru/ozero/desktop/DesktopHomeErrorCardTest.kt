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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomeErrorCardTest {
    @Test
    fun `home error stays dismissible without moving primary controls`() = runComposeUiTest {
        val error = mutableStateOf<String?>(null)
        val fixture = HomeErrorPageFixture(
            appMode = DesktopAppMode.EXPERT,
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
        val error = mutableStateOf<String?>(null)
        val longError = (1..48).joinToString("\n") { "Ошибка протокола $it требует настройки." }
        val fixture = HomeErrorPageFixture(
            appMode = DesktopAppMode.EXPERT,
            manualEngineId = "WARP",
            engineAutoPriority = listOf("WARP", "BYEDPI", "SINGBOX"),
            supportedEngineIds = setOf("WARP", "BYEDPI", "SINGBOX"),
            width = 320.dp,
            height = 480.dp,
        )
        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.8f)) {
                HomeErrorPage(fixture.copy(profileError = error.value))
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
}

private data class HomeErrorPageFixture(
    val profileError: String? = null,
    val connectionError: String? = null,
    val appMode: DesktopAppMode = DesktopAppMode.SIMPLE,
    val manualEngineId: String? = null,
    val engineAutoPriority: List<String> = listOf("WARP", "SINGBOX"),
    val supportedEngineIds: Set<String> = emptySet(),
    val width: Dp = 460.dp,
    val height: Dp = 800.dp,
)

@Composable
private fun HomeErrorPage(fixture: HomeErrorPageFixture) {
    Box(Modifier.size(fixture.width, fixture.height)) {
        OzeroDesktopTheme {
            HomePage(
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
                        appMode = fixture.appMode,
                        manualEngineId = fixture.manualEngineId,
                        engineAutoPriority = fixture.engineAutoPriority,
                        supportedEngineIds = fixture.supportedEngineIds,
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
