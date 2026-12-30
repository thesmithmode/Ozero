package ru.ozero.desktop

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopHomeScreenFixture.UnconfiguredEngineFixture
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomePowerControlTest {
    private val fixture = DesktopHomeScreenFixture()

    @Test
    fun `Auto falling back to standalone ByeDPI announces local mode and stops the local engine`() = runComposeUiTest {
        fixture.access.value = DesktopHomeAccess.Local
        val actions = mutableListOf<String>()
        setContent {
            fixture.home(
                compact = true,
                otherSessionLabel = "ByeDPI",
                otherSessionState = DesktopVpnController.State.VERIFIED,
                otherSessionActive = true,
                onDisconnectOther = { actions += "stop" },
            )
        }
        onNodeWithText("Подключение…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertTextEquals("ByeDPI")
        onNodeWithText("Подключено").assertDoesNotExist()
        onNodeWithContentDescription("Отключить VPN").assertDoesNotExist()
        onNodeWithContentDescription("Остановить ByeDPI").assertIsEnabled().performClick()
        assertEquals(listOf("stop"), actions)
    }

    @Test
    fun `available idle home connects and unavailable engine disables the power control`() = runComposeUiTest {
        val selectedEngineAvailable = mutableStateOf(false)
        var connectCount = 0
        setContent {
            fixture.home(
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
    fun `manual selection can report an unavailable runtime on connect`() = runComposeUiTest {
        var connectCount = 0
        setContent {
            fixture.home(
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
            fixture.home(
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
            fixture.home(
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
            fixture.home(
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
        fixture.unconfiguredEngineFixture = UnconfiguredEngineFixture(supported = true)
        setContent {
            fixture.home(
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
            fixture.home(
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
            fixture.home(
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
            fixture.home(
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
            fixture.home(
                state = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                onDisconnect = { disconnectCount++ },
            )
        }

        onNodeWithText("Подключение…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertDoesNotExist()
        onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()

        assertEquals(1, disconnectCount)
    }

    @Test
    fun `home action and error presentation matrix covers secondary session and combined errors`() =
        runComposeUiTest {
            val actions = mutableListOf<String>()
            setContent {
                fixture.home(
                    otherSessionActive = true,
                    otherSessionLabel = "Другой движок",
                    otherSessionState = DesktopVpnController.State.VERIFIED,
                    onDisconnectOther = { actions += "disconnect-other" },
                )
            }

            onNodeWithContentDescription("Отключить VPN").assertIsEnabled().performClick()
            assertEquals(listOf("disconnect-other"), actions)

            setContent {
                fixture.home(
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
            fixture.home(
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
            fixture.home(
                otherSessionLabel = "WARP",
                otherSessionState = DesktopVpnController.State.STARTING,
                otherSessionOperationPending = true,
            )
        }

        onNodeWithText("Подключение…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertIsDisplayed().assertTextEquals("WARP")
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
                fixture.home(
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
}
