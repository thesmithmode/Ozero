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
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

@OptIn(ExperimentalTestApi::class)
internal class MainHomeSessionContentTest : MainAppContentFixture() {
    @Test
    fun `returning home shows the current failure instead of the pending session`() {
        content(configure = { showPendingSession("direct-singbox") }) { state ->
            onNodeWithContentDescription("Отменить подключение").assertExists()
            runOnIdle { state.navigationState.openTab(DesktopTab.Settings) }
            settle()
            assertEquals(DesktopTab.Settings, state.selectedTab)
            runOnIdle {
                state.connectionSnapshot = state.connectionSnapshot.copy(
                    state = State.FAILED,
                    operationPending = false,
                    errorMessage = "route unavailable",
                )
                state.homeFailureCleanupComplete = false
                state.navigationState.openTab(DesktopTab.Home)
            }
            settle()
            onNodeWithContentDescription("Отменить подключение").assertDoesNotExist()
            onNodeWithText("Ошибка").assertExists()
            onNodeWithContentDescription("Отключить VPN").assertExists()
            assertEquals(DesktopPowerAction.STOP, state.homeModel(DesktopHomeAccess.Standard, null).powerAction())
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `selecting Auto after a failure clears the old status and opens Auto parameters`() {
        content(configure = {
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX")
            connectionSnapshot = connectionSnapshot.copy(state = State.FAILED, errorMessage = "route busy")
            homeFailureCleanupComplete = true
            profileError = "route busy"
        }) { state ->
            onNodeWithText("Ошибка").assertExists()
            click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}AUTO"))
            assertNull(state.profileError)
            assertNull(state.userPreferences.manualEngineId)
            onNodeWithText("Отключено").assertExists()
            onNodeWithText("Ошибка").assertDoesNotExist()
            click("Параметры")
            assertEquals(SettingsDestination.AutoMode, state.settingsDestination)
        }
    }

    @Test
    fun `an unconfigured engine remains selectable after failure and opens its parameters`() {
        content(configure = {
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX")
            connectionSnapshot = connectionSnapshot.copy(state = State.FAILED, errorMessage = "route busy")
            homeFailureCleanupComplete = true
            profileError = "route busy"
        }) { state ->
            assertNull(state.fptnToken)
            assertNull(state.selectedFptnServer)
            click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}FPTN"))
            assertEquals("FPTN", state.userPreferences.manualEngineId)
            assertNull(state.profileError)
            onNodeWithText("Отключено").assertExists()
            click("Параметры")
            assertEquals(SettingsDestination.Fptn, state.settingsDestination)
        }
    }

    @Test
    fun `the WARP chip keeps a saved MASQUE transport on the home screen`() {
        content(configure = {
            userPreferences = userPreferences.copy(manualEngineId = "MASQUE", warpTransportId = "MASQUE")
            preferencesStore.save(userPreferences)
        }) { state ->
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}MASQUE").assertDoesNotExist()
            click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}WARP"))
            assertEquals("MASQUE", state.userPreferences.manualEngineId)
            assertEquals("MASQUE", state.preferencesStore.load().manualEngineId)
            assertNull(state.homeSwitchSelection)
        }
    }

    @Test
    fun `saved MASQUE readiness does not wait for an old WARP selection`() {
        content(configure = {
            userPreferences =
                userPreferences.copy(manualEngineId = "WARP", warpTransportId = "MASQUE", autoConnect = true)
            warpProfiles = emptyList()
            warpRuntimeSupport =
                windowsWarpSupport(serviceAvailable = true).copy(state = DesktopWarpRuntimeState.CHECKING)
        }) { state ->
            val model = state.homeModel(DesktopHomeAccess.Standard, null)
            assertEquals("MASQUE", state.userPreferences.effectiveManualEngineId())
            assertEquals(state.desktopEngineAvailable("MASQUE"), model.controls.selectedEngineAvailable)
            assertEquals(state.desktopEngineSupported("MASQUE"), model.controls.selectedEngineSupported)
            assertEquals(false, state.awaitingWarp)
            assertEquals(
                state.autoConnectAtLaunch && !state.autoConnectStartupHandled && !state.desktopBackupRestoring,
                model.autoConnectAtLaunch,
            )
        }
    }

    @Test
    fun `changing engine after incomplete cleanup retains failure and opens the new parameters`() {
        content(configure = {
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX")
            connectionSnapshot = connectionSnapshot.copy(state = State.FAILED, errorMessage = "route busy")
        }) { state ->
            click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA"))
            assertEquals("OPERA", state.userPreferences.manualEngineId)
            onNodeWithText("Ошибка").assertExists()
            assertEquals(DesktopPowerAction.STOP, state.homeModel(DesktopHomeAccess.Standard, null).powerAction())
            click("Параметры")
            assertEquals(SettingsDestination.Opera, state.settingsDestination)
        }
    }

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
    fun `an unconfigured engine is saved before opening its parameters while idle`() {
        content(configure = {
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX")
            preferencesStore.save(userPreferences)
        }) { state ->
            assertNull(state.fptnToken)
            assertNull(state.selectedFptnServer)
            click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}FPTN"))
            assertEquals("FPTN", state.preferencesStore.load().manualEngineId)
            assertEquals(false, state.autoConnectPending)
            assertNull(state.homeSwitchSelection)
            onNodeWithText("Отключено").assertExists()
            click("Параметры")
            assertEquals(SettingsDestination.Fptn, state.settingsDestination)
            click(onNodeWithContentDescription("Назад"))
            assertEquals(DesktopTab.Home, state.selectedTab)
            assertEquals("FPTN", state.userPreferences.manualEngineId)
        }
    }

    @ParameterizedTest
    @EnumSource(value = State::class, names = ["STARTING", "VERIFIED"])
    fun `selecting an unconfigured engine preserves the active session`(sessionState: State) {
        content(configure = {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            userPreferences = userPreferences.copy(manualEngineId = "WARP")
            preferencesStore.save(userPreferences)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(engineId = "warp", state = sessionState)
        }) { state ->
            assertNull(state.fptnToken)
            assertNull(state.selectedFptnServer)
            val fptn = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}FPTN")
            blockWrites(DesktopPaths.current.preferences()) {
                click(fptn)
                assertEquals("WARP", state.userPreferences.manualEngineId)
                assertEquals("Не удалось сохранить выбранный движок в настройках ПК.", state.profileSaveError)
            }
            click(fptn)
            assertEquals("FPTN", state.userPreferences.manualEngineId)
            assertEquals("FPTN", state.preferencesStore.load().manualEngineId)
            assertEquals(sessionState, state.proxyConnectionSnapshot.state)
            assertNull(state.homeSwitchSelection)
            assertEquals(false, state.autoConnectPending)
            onNodeWithText("Переключить движок").assertDoesNotExist()
            click("Параметры")
            assertEquals(SettingsDestination.Fptn, state.settingsDestination)
            assertEquals(sessionState, state.proxyConnectionSnapshot.state)
        }
    }

    @Test
    fun `only a saved different configured selection requests a switch`() {
        content(configure = {
            userPreferences = userPreferences.copy(
                manualEngineId = "SINGBOX",
                operaServerAddress = "node.example,192.0.2.1:443",
            )
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(engineId = "singbox", state = State.VERIFIED)
        }) { state ->
            var requests = 0
            runOnIdle {
                state.selectManualEngine("SINGBOX") { requests++ }
            }
            blockWrites(DesktopPaths.current.preferences()) {
                runOnIdle { state.selectManualEngine("OPERA") { requests++ } }
            }
            assertEquals(0, requests)
            runOnIdle {
                state.selectManualEngine("OPERA") {
                    requests++
                    assertEquals(DesktopHomeSwitchSelection("OPERA", "SINGBOX"), state.homeSwitchSelection)
                    assertEquals("OPERA", state.preferencesStore.load().manualEngineId)
                }
            }
            assertEquals(1, requests)
            assertEquals(State.VERIFIED, state.proxyConnectionSnapshot.state)
        }
    }

    @Test
    fun `selecting a configured engine while idle does not start a session`() {
        content(configure = {
            userPreferences = userPreferences.copy(operaServerAddress = "node.example,192.0.2.1:443")
        }) { state ->
            var requests = 0
            runOnIdle { state.selectManualEngine("OPERA") { requests++ } }
            assertEquals("OPERA", state.userPreferences.manualEngineId)
            assertEquals(0, requests)
        }
    }

    @Test
    fun `selecting the active engine cancels a queued switch`() {
        content(configure = {
            userPreferences = userPreferences.copy(manualEngineId = "OPERA")
            connectionSnapshot = connectionSnapshot.copy(state = State.VERIFIED)
            homeSwitchSelection = DesktopHomeSwitchSelection("OPERA", "SINGBOX")
            homeSwitchQueued = true
            autoConnectPending = true
        }) { state ->
            runOnIdle {
                state.selectManualEngine("SINGBOX") { error("A cancelled switch must not start") }
            }
            assertNull(state.homeSwitchSelection)
            assertEquals(false, state.homeSwitchQueued)
            assertEquals("SINGBOX", state.userPreferences.manualEngineId)
        }
    }
}
