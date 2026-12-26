package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.shared.routingui.RoutingGroupAction

@OptIn(ExperimentalTestApi::class)
internal class MainEngineRetryContentTest : MainAppContentFixture() {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `all engine Karing prompts show explicit consent and retry revalidates the route`() {
        saveLocalFptnToken()
        val snapshots = AtomicInteger()
        val prompt = DesktopRouteConflictPrompt(
            "WARP", "tun0", "karing", DesktopVpnHandoverManager.KARING, testHandoverRoute, 1,
        )
        content(configure = {
            handoverPrompt = prompt
            takeoverRouteSnapshot = {
                snapshots.incrementAndGet()
                emptySet()
            }
            karingHandover = KaringHandover(
                linuxPreflight = { error("The changed route must be rejected first") },
                snapshot = { error("The changed route must be rejected first") },
                send = { error("The changed route must not be disconnected") },
                windows = { false },
            )
        }) { state ->
            val engines = listOf("WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE", "GFVPN")
            for (engine in engines) {
                runOnIdle { state.handoverPrompt = prompt.copy(engineId = engine) }
                settle()
                onNodeWithText("Отключить и продолжить").assertIsEnabled()
                onNodeWithText("Повторить").assertDoesNotExist()
            }
            runOnIdle { state.handoverPrompt = prompt.copy(engineId = "FPTN") }
            settle()
            click("Отключить и продолжить")
            awaitState { state.handoverRetryError != null }
            val expected = "VPN изменился или его маршрут не удалось определить. Повторите подключение."
            assertEquals(expected, state.handoverRetryError)
            assertTrue(snapshots.get() > 0)
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `queued manual retry never becomes automatic consent when policy becomes safe`() {
        val preflights = AtomicInteger()
        val prompt = DesktopRouteConflictPrompt(
            "MASQUE", "tun0", null, DesktopVpnHandoverManager.NETWORK_MANAGER, testHandoverRoute,
        )
        content(configure = {
            check(routingEditor.setFinal(RoutingGroupAction.engine("fptn")))
            handoverPrompt = prompt
            takeoverRouteSnapshot = { setOf(testHandoverRoute) }
            karingHandover = KaringHandover(
                linuxPreflight = {
                    preflights.incrementAndGet()
                    null
                },
                snapshot = { setOf(testHandoverRoute) },
                send = { error("Manual retry must not disconnect a VPN") },
                windows = { false },
            )
        }) { state ->
            val queued = checkNotNull(
                onNodeWithText("Повторить").fetchSemanticsNode().config[SemanticsActions.OnClick].action,
            )
            runOnIdle { assertTrue(state.routingEditor.setFinal(RoutingGroupAction.Auto)) }
            settle()
            onNodeWithText("Отключить и продолжить").assertIsEnabled()
            runOnIdle { queued() }
            awaitState { state.handoverRetryError != null }
            assertEquals(0, preflights.get())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `policy changes switch a confirmed helper handover to manual retry`() {
        val prompt = DesktopRouteConflictPrompt(
            "MASQUE", "tun0", null, DesktopVpnHandoverManager.NETWORK_MANAGER, testHandoverRoute,
        )
        content(configure = { handoverPrompt = prompt }) { state ->
            onNodeWithText("Отключить и продолжить").assertIsEnabled()
            runOnIdle { assertTrue(state.routingEditor.setFinal(RoutingGroupAction.engine("urnetwork"))) }
            settle()
            onNodeWithText("Отключить и продолжить").assertDoesNotExist()
            onNodeWithText("Повторить").assertIsEnabled()
            onNodeWithText("не может безопасно отключить", substring = true).assertExists()
        }
    }

    private fun DesktopAppState.cancelSwitchDuringCleanup(cancellations: AtomicInteger? = null) {
        switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
            readState = {
                if (engineSwitch.cancelDuringCleanup()) cancellations?.incrementAndGet()
                State.STOPPED
            },
            cancelStart = { error("No active start") },
            stop = { error("No active session") },
        )
    }

    @Test
    fun `queued handover clicks cannot duplicate a retry or dismiss a newer prompt`() {
        val cancellations = AtomicInteger()
        val prompt = DesktopRouteConflictPrompt(
            "MASQUE", "tun0", null, DesktopVpnHandoverManager.NETWORK_MANAGER, testHandoverRoute,
        )
        content(configure = {
            configureTestHandoverRoute()
            handoverPrompt = prompt
            cancelSwitchDuringCleanup(cancellations)
        }) { state ->
            fun queued(text: String) =
                checkNotNull(onNodeWithText(text).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            val retry = queued("Отключить и продолжить")
            val dismiss = queued("Оставить как есть")
            val generation = state.desktopIpMetadataRequestGeneration.get()
            runOnIdle {
                val queuedClicks = {
                    retry()
                    retry()
                    dismiss()
                    assertSame(prompt, state.handoverPrompt)
                    assertEquals(generation, state.desktopIpMetadataRequestGeneration.get())
                }
                if (SwingUtilities.isEventDispatchThread()) {
                    queuedClicks()
                } else {
                    SwingUtilities.invokeAndWait(queuedClicks)
                }
            }
            awaitMessage("Подключение отменено.")
            assertEquals(1, cancellations.get())
            val replacement = prompt.copy(engineId = "WARP")
            runOnIdle {
                state.handoverPrompt = replacement
                retry()
                dismiss()
                assertSame(replacement, state.handoverPrompt)
                assertEquals(generation, state.desktopIpMetadataRequestGeneration.get())
            }
            settle()
            assertEquals(1, cancellations.get())
            click("Оставить как есть")
            assertNull(state.handoverPrompt)
        }
    }

    @Test
    fun `a rejected handover stays open for retry and a cancelled retry replaces the failure`() {
        val prompt = DesktopRouteConflictPrompt(
            "MASQUE", "tun0", null, DesktopVpnHandoverManager.NETWORK_MANAGER, testHandoverRoute,
        )
        content(configure = {
            configureTestHandoverRoute()
            handoverPrompt = prompt
            cancelSwitchDuringCleanup()
        }) { state ->
            val retry = "Отключить и продолжить"
            val rejected = "Не удалось запустить выбранный движок."
            runBlocking {
                state.engineSwitch.connect(prompt.engineId, emptyList()) {
                    click(retry)
                    awaitMessage(rejected)
                    DesktopEngineStartOutcome.Cancelled
                }
            }
            assertSame(prompt, state.handoverPrompt)
            onNodeWithText(retry).assertIsEnabled()
            click(retry)
            awaitMessage("Подключение отменено.")
            onNodeWithText(rejected).assertDoesNotExist()
            assertFalse(state.handoverRetryInProgress)
            assertSame(prompt, state.handoverPrompt)
            click("Оставить как есть")
            assertNull(state.handoverPrompt)
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `manual-only route conflict offers a retry without disconnect consent`() {
        val prompt = DesktopRouteConflictPrompt(
            "MASQUE", "tun0", null, DesktopVpnHandoverManager.NETWORK_MANAGER, observedRoute = null,
        )
        content(configure = {
            handoverPrompt = prompt
            cancelSwitchDuringCleanup()
        }) { state ->
            onNodeWithText("Отключить и продолжить").assertDoesNotExist()
            onNodeWithText("Повторить").assertIsEnabled()
            val generation = state.desktopIpMetadataRequestGeneration.get()
            val rejected = state.retryDesktopHandover(prompt).get()
            assertTrue(rejected is DesktopEngineStartOutcome.Failed)
            assertEquals(generation, state.desktopIpMetadataRequestGeneration.get())
            click("Повторить")
            awaitMessage("Подключение отменено.")
            assertFalse(state.handoverRetryInProgress)
            assertSame(prompt, state.handoverPrompt)
            onNodeWithText("Повторить").assertIsEnabled()
            click("Оставить как есть")
            assertNull(state.handoverPrompt)
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `WARP settings keep the selected profile on rejection and clear the error on cancellation`() {
        val slot = localWarpSlot("Selected")
        content(SettingsDestination.Warp, configure = {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            warpProfiles = listOf(slot)
            preferredWarpProfileId = slot.id
            cancelSwitchDuringCleanup()
        }) { state ->
            val rejected = "Другое переключение уже выполняется."
            runBlocking {
                state.engineSwitch.connect("WARP", emptyList()) {
                    click("Подключить")
                    awaitMessage(rejected)
                    DesktopEngineStartOutcome.Cancelled
                }
            }
            assertEquals(slot.id, state.preferredWarpProfileId)
            click("Подключить")
            awaitState { state.warpProfileError == null }
            settle()
            onNodeWithText(rejected).assertDoesNotExist()
            onNodeWithText("Подключить").assertIsEnabled()
            assertEquals(slot.id, state.preferredWarpProfileId)
            assertNull(state.warpFirstConnectCancellation.get())
            assertNull(state.warpRegistrationJob)
        }
    }

    @Test
    fun `an active connection or pending automatic attempt dismisses unconfirmed fallback consent`() {
        content(SettingsDestination.AutoMode, configure = {
            userPreferences = userPreferences.copy(
                manualEngineId = "FPTN",
                urNetworkTermsAccepted = false,
                engineAutoPriority = listOf("WARP", "URNETWORK"),
            )
        }) { state ->
            val consent = "Условия URnetwork и выбор Авто"
            val title = "Условия URnetwork"
            click(consent)
            onNodeWithText(title).assertExists()
            runOnIdle { state.autoConnectPending = true }
            settle()
            onNodeWithText(title).assertDoesNotExist()
            onNodeWithText(consent).assertDoesNotExist()
            runOnIdle {
                state.autoConnectPending = false
                state.proxyConnectionSnapshot = state.proxyConnectionSnapshot.copy(
                    state = State.VERIFIED,
                    engineId = "opera",
                )
            }
            settle()
            onNodeWithText(consent).assertDoesNotExist()
            runOnIdle { state.proxyConnectionSnapshot = state.policyRuntime.snapshot() }
            settle()
            onNodeWithText(consent).assertIsEnabled()
            onNodeWithText(title).assertDoesNotExist()
            assertFalse(state.userPreferences.urNetworkTermsAccepted)
            assertEquals("FPTN", state.userPreferences.manualEngineId)
        }
    }
}
