package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

@OptIn(ExperimentalTestApi::class)
internal class MainHomeSessionContentTest : MainAppContentFixture() {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "warp", "fptn", "byedpi-singbox", "urnetwork", "singbox", "anonymous",
            "direct-warp", "direct-fptn", "direct-byedpi", "direct-urnetwork", "direct-singbox", "checking",
        ],
    )
    fun `a stale cancel click invalidates IP metadata and reports the finished operation`(owner: String) {
        content(configure = { showPendingSession(owner) }) { state ->
            val generation = state.desktopIpMetadataRequestGeneration.get()
            click(onNodeWithContentDescription("Отменить подключение"))
            assertEquals(generation + 1L, state.desktopIpMetadataRequestGeneration.get())
            assertEquals("Подключение уже завершилось; проверьте состояние соединения.", state.profileError)
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }

    private fun DesktopAppState.showPendingSession(owner: String) {
        when (owner) {
            "direct-warp" -> warpConnectionSnapshot = warpConnectionSnapshot.copy(
                state = DesktopWarpConnection.State.STARTING,
                operationPending = true,
            )
            "direct-fptn" -> fptnSnapshot = fptnSnapshot.copy(state = State.STARTING, operationPending = true)
            "direct-byedpi" -> {
                byeDpiOperationPending = true
                byeDpiState = State.STARTING
            }
            "direct-urnetwork" -> urNetworkSnapshot = urNetworkSnapshot.copy(
                state = UrnetworkDesktopConnection.State.STARTING,
            )
            "direct-singbox" -> connectionSnapshot = connectionSnapshot.copy(
                state = State.STARTING,
                operationPending = true,
            )
            "checking" -> {
                policyProbe = DesktopPolicyProbe { error("No session should be started") }
                proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.ACTIVE_UNVERIFIED)
            }
            else -> proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                engineId = owner.takeUnless { it == "anonymous" },
                state = State.STARTING,
                operationPending = true,
            )
        }
    }

    @Test
    fun `registration cancellation reaches the owning job without a spurious error`() {
        val registration = Job()
        try {
            content(configure = {
                warpRegistrationInProgress = true
                warpRegistrationJob = registration
            }) { state ->
                click(onNodeWithContentDescription("Отменить подключение"))
                assertTrue(registration.isCancelled)
                assertNull(state.profileError)
            }
        } finally {
            registration.cancel()
        }
    }

    @Test
    fun `queued cancel after WARP startup cannot disconnect the established session`() {
        content(configure = { showPendingSession("direct-warp") }) { state ->
            val cancel = onNodeWithContentDescription("Отменить подключение")
            val queued = checkNotNull(cancel.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            runOnIdle {
                state.warpConnectionSnapshot = state.warpConnectionSnapshot.copy(
                    state = DesktopWarpConnection.State.VERIFIED,
                    sessionPresent = true,
                    operationPending = false,
                )
                queued()
            }
            settle()
            assertEquals("Подключение уже завершилось; проверьте состояние соединения.", state.profileError)
            assertEquals("WARP", state.activeEngineId)
            onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
            cancel.assertDoesNotExist()
            runOnIdle {
                state.warpConnectionSnapshot = state.warpConnectionSnapshot.copy(
                    state = DesktopWarpConnection.State.STOPPING,
                    operationPending = true,
                )
            }
            settle()
            cancel.assertDoesNotExist()
            onNodeWithContentDescription("Отключить VPN").assertIsNotEnabled()
        }
    }

    @Test
    fun `disconnecting sessions never expose a second cancellation action`() {
        content { state ->
            runOnIdle {
                state.connectionSnapshot = state.connectionSnapshot.copy(
                    state = State.STOPPING,
                    operationPending = true,
                    disconnecting = true,
                )
            }
            settle()
            onNodeWithContentDescription("Отменить подключение").assertDoesNotExist()
            onNodeWithContentDescription("Отключить VPN").assertIsNotEnabled()
            runOnIdle {
                state.connectionSnapshot = state.connection.snapshot()
                state.proxyConnectionSnapshot = state.proxyConnectionSnapshot.copy(
                    state = State.STOPPING,
                    operationPending = true,
                    disconnecting = true,
                )
            }
            settle()
            onNodeWithContentDescription("Отменить подключение").assertDoesNotExist()
            onNodeWithContentDescription("Отключить VPN").assertIsNotEnabled()
        }
    }

    @Test
    fun `manual switching requires a different available engine and a successful preference write`() {
        content(configure = {
            appMode = DesktopAppMode.EXPERT
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            userPreferences = userPreferences.copy(manualEngineId = "WARP", appMode = appMode)
            preferencesStore.save(userPreferences)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(engineId = "warp", state = State.VERIFIED)
        }) { state ->
            onNodeWithText("Переключить движок").assertDoesNotExist()
            runOnIdle { state.proxyConnectionSnapshot = state.proxyConnectionSnapshot.copy(engineId = "opera") }
            settle()
            onNodeWithText("Переключить движок").assertIsEnabled()
            val auto = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}AUTO")
            blockWrites(DesktopPaths.current.preferences()) {
                click(auto)
                assertEquals("WARP", state.userPreferences.manualEngineId)
                assertEquals("Не удалось сохранить выбранный движок в настройках ПК.", state.profileSaveError)
            }
            click(auto)
            onNodeWithText("Переключить движок").assertDoesNotExist()
            assertNull(state.profileSaveError)
            assertNull(state.preferencesStore.load().manualEngineId)
        }
    }
}
