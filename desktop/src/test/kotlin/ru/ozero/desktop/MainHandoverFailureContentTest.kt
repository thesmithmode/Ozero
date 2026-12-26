package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager

@OptIn(ExperimentalTestApi::class)
internal class MainHandoverFailureContentTest : MainAppContentFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an interrupted cleanup reports the failure on both the retry dialog and WARP settings`(named: Boolean) {
        val slot = localWarpSlot("Selected")
        val message = if (named) "Previous session interrupted" else null
        val prompt = DesktopRouteConflictPrompt(
            "WARP", "tun0", null, DesktopVpnHandoverManager.NETWORK_MANAGER, testHandoverRoute,
        )
        content(SettingsDestination.Warp, configure = {
            configureTestHandoverRoute()
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            warpProfiles = listOf(slot)
            preferredWarpProfileId = slot.id
            handoverPrompt = prompt
            switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
                readState = { State.VERIFIED },
                cancelStart = { error("Previous session already started") },
                stop = { throw CompletionException(message, IOException("Interrupted cleanup")) },
            )
            handoverRetryGuard = prompt to engineSwitch.retryGuard(null, switchSessions)
        }) { state ->
            val context = state.coroutineScope.coroutineContext
            val testJob = SupervisorJob(context.job)
            state.coroutineScope = CoroutineScope(context + testJob)
            try {
                click("Отключить и продолжить")
                settle()
                assertEquals(message ?: "Не удалось повторить подключение.", state.handoverRetryError)
                assertEquals(prompt, state.handoverPrompt)
                onNodeWithText("Отключить и продолжить").assertIsEnabled()
                click("Оставить как есть")
                assertNull(state.handoverPrompt)
                click("Подключить")
                settle()
                assertEquals(message ?: "Не удалось безопасно подключить WARP.", state.warpProfileError)
                assertEquals(slot.id, state.preferredWarpProfileId)
                assertNull(state.warpFirstConnectCancellation.get())
                assertNull(state.policyRuntime.currentPolicySession)
            } finally {
                retireDesktopAppTestScope(testJob)
            }
        }
    }

    @Test
    fun `cancelling cleanup keeps the retry prompt open and shows the localized cancellation message`() {
        val prompt = DesktopRouteConflictPrompt(
            "MASQUE", "tun0", null, DesktopVpnHandoverManager.NETWORK_MANAGER, testHandoverRoute,
        )
        content(configure = {
            configureTestHandoverRoute()
            handoverPrompt = prompt
            switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
                readState = { State.VERIFIED },
                cancelStart = { error("Previous session already started") },
                stop = { throw CancellationException("internal cancellation detail") },
            )
            handoverRetryGuard = prompt to engineSwitch.retryGuard(null, switchSessions)
        }) { state ->
            click("Отключить и продолжить")
            settle()
            onNodeWithText("Подключение отменено.").assertExists()
            onNodeWithText("CancellationException", substring = true).assertDoesNotExist()
            onNodeWithText("internal cancellation detail", substring = true).assertDoesNotExist()
            onNodeWithText("Отключить и продолжить").assertIsEnabled()
            assertEquals(prompt, state.handoverPrompt)
            click("Оставить как есть")
            assertNull(state.handoverPrompt)
        }
    }
}
