package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

internal class DesktopAppHomeProjectionTest : MainDesktopActionFixture() {
    @Test
    fun `URnetwork disconnect failure does not expose exception text and follows language changes`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val failures = listOf(
                IllegalStateException("Частное имя PRIVATE_MARKER"),
                LinuxHelperBrokerException(
                    "PRIVATE_MARKER", errorCode = "ROUTE_CONFLICT",
                    conflictInterface = "private0", conflictOwner = "PRIVATE_MARKER",
                ),
            )
            failures.forEach { failure ->
                reportUrnetworkDisconnectFailure(failure)
                assertEquals("Не удалось отключить URnetwork.", profileError)
            }
            userPreferences = userPreferences.copy(languageTag = "en")
            assertEquals("Could not disconnect URnetwork.", profileError)
        }
    }

    @Test
    fun `regional probe guidance is exposed without inventing a connection failure`() {
        with(desktop) {
            val result = LinuxPolicyProbeResult.Unavailable(
                "Маршрутизация: ipapi.co — Текущий движок",
                LinuxPolicyProbeResult.UnavailableKind.REGIONAL_RULE_AMBIGUOUS,
            )
            val model = homeModel(DesktopHomeAccess.Unconfirmed, result)
            assertEquals(result.message, model.policyGuidance)
            assertNull(model.profileError)
            assertNull(
                homeModel(
                    DesktopHomeAccess.Unconfirmed,
                    result.copy(kind = LinuxPolicyProbeResult.UnavailableKind.CHECKER_UNAVAILABLE),
                ).policyGuidance,
            )
        }
    }

    @Test
    fun `failed home selection keeps the running engine and retry saves before switching`() {
        val store = DesktopPreferencesStore()
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "SINGBOX",
                operaServerAddress = "node.example,192.0.2.1:443",
            )
            store.save(userPreferences)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            profileError = "Existing failure"
            var switches = 0
            blockWrites(DesktopPaths.current.preferences()) {
                assertFalse(selectManualEngine("OPERA") { switches++ })
                assertEquals("SINGBOX", userPreferences.manualEngineId)
                assertEquals("Existing failure", profileError)
                assertNotNull(profileSaveError)
                assertNull(homeSwitchSelection)
                assertEquals(0, switches)
            }
            assertEquals("SINGBOX", store.load().manualEngineId)
            assertTrue(selectManualEngine("OPERA") { switches++ })
            assertEquals("OPERA", store.load().manualEngineId)
            assertNull(profileSaveError)
            assertNull(profileError)
            assertEquals(1, switches)
            assertTrue(selectManualEngine("OPERA") { switches++ })
            assertEquals(1, switches)
        }
    }

    @Test
    fun `IPv6 preference cannot change during a VPN session or pending operation`() {
        with(desktop) {
            userPreferences = userPreferences.copy(ipv6Enabled = true)
            connectionSnapshot = connectionSnapshot.copy(state = State.VERIFIED)
            saveIpv6Preference(false)
            assertTrue(userPreferences.ipv6Enabled)
            connectionSnapshot = connectionSnapshot.copy(state = State.STOPPED, operationPending = true)
            saveIpv6Preference(false)
            assertTrue(userPreferences.ipv6Enabled)
            connectionSnapshot = connectionSnapshot.copy(operationPending = false)
            saveIpv6Preference(false)
            assertFalse(userPreferences.ipv6Enabled)
            assertFalse(DesktopPreferencesStore().load().ipv6Enabled)
        }
    }

    @Test
    fun `changing engine configuration invalidates pending automatic attempts`() {
        with(desktop) {
            var selection = autoHistory.selection(listOf("link"), listOf("BYEDPI"))
            byeDpiSettings = byeDpiSettings.copy(args = byeDpiSettings.args + " ")
            assertFalse(selection.isCurrent())
            selection = autoHistory.selection(listOf("link"), listOf("FPTN"))
            fptnRawToken = "changed"
            assertFalse(selection.isCurrent())
            selection = autoHistory.selection(listOf("link"), listOf("GFVPN"))
            gfVpnSettings = gfVpnSettings.copy(manualLinks = "changed")
            assertFalse(selection.isCurrent())
            selection = autoHistory.selection(listOf("link"), listOf("MASQUE"))
            val nextTransport = MasqueTransport.entries.first { it != masqueSettings.transport }
            masqueSettings = masqueSettings.copy(transport = nextTransport)
            assertFalse(selection.isCurrent())
        }
    }

    @Test
    fun `home identifies the chain when both its components are active`() {
        with(desktop) {
            byeDpiState = State.VERIFIED
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "byedpi-singbox")
            assertEquals("byedpi-singbox", homeOtherSession().label)
        }
    }

    @Test
    fun `home projects the highest priority session and preserves pending state`() {
        with(desktop) {
            assertFalse(homeOtherSession().active)
            assertNull(homeOtherSession().label)
            warpConnectionSnapshot = warpConnectionSnapshot.copy(
                state = DesktopWarpConnection.State.VERIFIED,
                sessionPresent = true,
            )
            assertEquals("WARP", homeOtherSession().label)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            assertEquals("WARP", homeOtherSession().label)
            warpConnectionSnapshot = warpConnectionSnapshot.copy(sessionPresent = false)
            assertEquals("singbox", homeOtherSession().label)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(engineId = null)
            assertEquals("Proxy", homeOtherSession().label)
            byeDpiState = State.VERIFIED
            assertEquals("ByeDPI", homeOtherSession().label)
            fptnSnapshot = fptnSnapshot.copy(state = State.STARTING, operationPending = true)
            assertEquals("FPTN", homeOtherSession().label)
            assertTrue(homeOtherSession().operationPending)
            urNetworkSnapshot = urNetworkSnapshot.copy(state = UrnetworkDesktopConnection.State.CONNECTED)
            assertEquals("URnetwork", homeOtherSession().label)
            assertEquals(State.ACTIVE_UNVERIFIED, homeOtherSession().state)
            autoConnectPending = true
            assertEquals(State.STARTING, homeOtherSession().state)
            assertTrue(homeOtherSession().operationPending)
        }
    }

    @Test
    fun `home no longer reports a verified transport once its policy tunnel starts stopping`() {
        with(desktop) {
            val stopping = proxyConnectionSnapshot.copy(
                state = State.STOPPING,
                operationPending = true,
                disconnecting = true,
            )
            proxyConnectionSnapshot = stopping.copy(engineId = "fptn")
            fptnSnapshot = fptnSnapshot.copy(state = State.VERIFIED)
            val fptn = homeModel(DesktopHomeAccess.Standard, null).session.otherSession
            assertEquals("FPTN", fptn.label)
            assertEquals(State.STOPPING, fptn.state)
            assertTrue(fptn.operationPending)

            fptnSnapshot = fptnSnapshot.copy(state = State.STOPPED)
            proxyConnectionSnapshot = stopping.copy(engineId = "warp")
            warpConnectionSnapshot = warpConnectionSnapshot.copy(
                state = DesktopWarpConnection.State.VERIFIED,
                sessionPresent = true,
            )
            assertEquals(
                OzeroDesktopBackdropState.Off,
                desktopHomeBackdropState(
                    connectionSnapshot, warpConnectionSnapshot, proxyConnectionSnapshot, byeDpiState,
                ),
            )
            warpConnectionSnapshot = warpConnectionSnapshot.copy(
                state = DesktopWarpConnection.State.STOPPED,
                sessionPresent = false,
            )
            // A queued Home attempt still has the WARP label even after the egress itself has stopped.
            userPreferences = userPreferences.copy(manualEngineId = "WARP")
            autoConnectPending = true
            val finishing = homeModel(DesktopHomeAccess.Standard, null).session.otherSession
            assertEquals(State.STOPPING, finishing.state)
            assertTrue(finishing.active)
            assertEquals(
                OzeroDesktopBackdropState.Off,
                desktopHomeBackdropState(
                    connectionSnapshot.copy(state = State.VERIFIED, disconnecting = true),
                    warpConnectionSnapshot,
                    proxyConnectionSnapshot.copy(
                        state = State.STOPPED,
                        operationPending = false,
                        disconnecting = false,
                    ),
                    byeDpiState,
                ),
            )
        }
    }

    @Test
    fun `cancel is offered for starts and checks but not for stopping sessions`() {
        with(desktop) {
            assertFalse(homeShowsCancel(DesktopHomeAccess.Standard))
            assertTrue(homeShowsCancel(DesktopHomeAccess.Checking))
            autoConnectPending = true
            assertTrue(homeShowsCancel(DesktopHomeAccess.Standard))
            autoConnectPending = false
            connectionSnapshot = connectionSnapshot.copy(operationPending = true, disconnecting = true)
            assertFalse(homeShowsCancel(DesktopHomeAccess.Standard))
            connectionSnapshot = connectionSnapshot.copy(disconnecting = false)
            assertTrue(homeShowsCancel(DesktopHomeAccess.Standard))
            connectionSnapshot = connectionSnapshot.copy(operationPending = false)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(operationPending = true, disconnecting = true)
            assertFalse(homeShowsCancel(DesktopHomeAccess.Standard))
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(disconnecting = false)
            assertTrue(homeShowsCancel(DesktopHomeAccess.Standard))
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(operationPending = false)
            warpConnectionSnapshot = warpConnectionSnapshot.copy(
                state = DesktopWarpConnection.State.STARTING,
                operationPending = true,
            )
            assertTrue(homeShowsCancel(DesktopHomeAccess.Standard))
            warpConnectionSnapshot = warpConnectionSnapshot.copy(state = DesktopWarpConnection.State.STOPPING)
            assertFalse(homeShowsCancel(DesktopHomeAccess.Standard))
            fptnSnapshot = fptnSnapshot.copy(state = State.STARTING, operationPending = true)
            assertTrue(homeShowsCancel(DesktopHomeAccess.Standard))
            fptnSnapshot = fptnSnapshot.copy(state = State.STOPPING)
            assertFalse(homeShowsCancel(DesktopHomeAccess.Standard))
            byeDpiOperationPending = true
            byeDpiState = State.STARTING
            assertTrue(homeShowsCancel(DesktopHomeAccess.Standard))
            byeDpiState = State.STOPPING
            assertFalse(homeShowsCancel(DesktopHomeAccess.Standard))
            urNetworkSnapshot = urNetworkSnapshot.copy(state = UrnetworkDesktopConnection.State.STARTING)
            assertTrue(homeShowsCancel(DesktopHomeAccess.Standard))
            urNetworkSnapshot = urNetworkSnapshot.copy(state = UrnetworkDesktopConnection.State.STOPPING)
            assertFalse(homeShowsCancel(DesktopHomeAccess.Standard))
        }
    }

    @Test
    fun `a newer selection replaces the queued target without starting a second switch`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "OPERA",
                operaServerAddress = "node.example,192.0.2.1:443",
                engineAutoPriority = listOf("OPERA"),
            )
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            homeSwitchSelection = DesktopHomeSwitchSelection("OPERA", "SINGBOX")
            homeSwitchQueued = true
            autoConnectPending = true
            assertTrue(selectManualEngine(null) { error("Queued switch must not start immediately") })
            assertEquals(DesktopHomeSwitchSelection(null, "SINGBOX"), homeSwitchSelection)
            assertTrue(homeSwitchQueued)
            assertNull(userPreferences.manualEngineId)
        }
    }

    @Test
    fun `an unowned pending switch cannot queue another connection`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "SINGBOX",
                operaServerAddress = "node.example,192.0.2.1:443",
            )
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            autoConnectPending = true
            assertTrue(selectManualEngine("OPERA") { error("No active attempt can be cancelled") })
            assertFalse(homeSwitchQueued)
            assertNull(homeSwitchSelection)
            assertEquals("OPERA", userPreferences.manualEngineId)
        }
    }

    @Test
    fun `selecting WARP without a profile cancels a queued switch`() {
        with(desktop) {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            userPreferences = userPreferences.copy(manualEngineId = "OPERA")
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            homeSwitchSelection = DesktopHomeSwitchSelection("OPERA", "SINGBOX")
            homeSwitchQueued = true
            autoConnectPending = true
            assertTrue(selectManualEngine("WARP") { error("No WARP profile can be started") })
            assertFalse(homeSwitchQueued)
            assertNull(homeSwitchSelection)
        }
    }

    @Test
    fun `dismissed failures are hidden only after operations settle`() {
        with(desktop) {
            connectionSnapshot = connectionSnapshot.copy(state = State.FAILED, errorMessage = "offline")
            homeDismissedFailure = true
            homeFailureCleanupComplete = true
            var model = homeModel(DesktopHomeAccess.Standard, null)
            assertEquals(State.STOPPED, model.session.connection.snapshot.state)
            assertNull(model.session.connection.snapshot.errorMessage)
            connectionSnapshot = connectionSnapshot.copy(operationPending = true)
            model = homeModel(DesktopHomeAccess.Standard, null)
            assertEquals(State.FAILED, model.session.connection.snapshot.state)
            connectionSnapshot = connectionSnapshot.copy(state = State.STOPPED, operationPending = false)
            fptnSnapshot = fptnSnapshot.copy(state = State.FAILED, operationPending = false)
            model = homeModel(DesktopHomeAccess.Failed, null)
            assertFalse(model.session.otherSession.active)
            fptnSnapshot = fptnSnapshot.copy(operationPending = true)
            model = homeModel(DesktopHomeAccess.Failed, null)
            assertTrue(model.session.otherSession.active)
            assertFalse(model.showCancelConnect)
        }
    }

    @Test
    fun `home controls reflect selection, configuration and queued switching independently`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "OPERA",
                operaServerAddress = "node.example,192.0.2.1:443",
                engineAutoPriority = listOf("OPERA"),
            )
            var model = homeModel(DesktopHomeAccess.Standard, null)
            assertTrue(model.controls.selectedEngineAvailable)
            assertTrue(model.controls.selectedEngineSupported)
            assertEquals("OPERA", model.controls.uiSelectedEngineId)
            homeSwitchSelection = DesktopHomeSwitchSelection(null, "SINGBOX")
            model = homeModel(DesktopHomeAccess.Standard, null)
            assertTrue(model.session.switching)
            assertEquals("SINGBOX", model.session.switchingFrom)
            assertNull(model.controls.uiSelectedEngineId)
            homeSwitchSelection = null
            userPreferences = userPreferences.copy(
                manualEngineId = null,
                operaServerAddress = null,
                engineAutoPriority = listOf("MASQUE"),
            )
            model = homeModel(DesktopHomeAccess.Standard, null)
            assertFalse(model.controls.selectedEngineAvailable)
            assertFalse(model.controls.selectedEngineSupported)
            userPreferences = userPreferences.copy(engineAutoPriority = listOf("OPERA"))
            model = homeModel(DesktopHomeAccess.Standard, null)
            assertTrue(model.controls.selectedEngineAvailable)
        }
    }

    @Test
    fun `WARP diagnostics are shown only for an undismissed failure`() {
        with(desktop) {
            warpConnectionSnapshot = warpConnectionSnapshot.copy(
                state = DesktopWarpConnection.State.FAILED,
                errorMessage = "handshake failed",
            )
            assertEquals(
                "handshake failed",
                homeModel(DesktopHomeAccess.Standard, null).session.warpSnapshot.errorMessage,
            )
            homeDismissedFailure = true
            assertEquals(
                "handshake failed",
                homeModel(DesktopHomeAccess.Standard, null).session.warpSnapshot.errorMessage,
            )
            homeFailureCleanupComplete = true
            assertNull(homeModel(DesktopHomeAccess.Standard, null).session.warpSnapshot.errorMessage)
            homeDismissedFailure = false
            warpConnectionSnapshot = warpConnectionSnapshot.copy(state = DesktopWarpConnection.State.STOPPED)
            assertNull(homeModel(DesktopHomeAccess.Standard, null).session.warpSnapshot.errorMessage)
        }
    }

    @Test
    fun `first click after cancelled URnetwork cleanup uses live ownership rather than a stale failure`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "URNETWORK")
            urNetworkSnapshot = urNetworkSnapshot.copy(
                state = UrnetworkDesktopConnection.State.FAILED, cleanupPending = true,
            )
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(reservedEngineIds = listOf("urnetwork"))
            finishDesktopConnect(DesktopAutoConnectCoordinator.Result.Cancelled, null, "URNETWORK")
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, urNetworkConnection.snapshot().state)
            assertEquals(State.STOPPED, policyRuntime.snapshot().state)
            val model = homeModel(DesktopHomeAccess.Standard, null)
            assertEquals(DesktopPowerAction.START, model.powerAction())
        }
    }

    @Test
    fun `first Opera click starts after URnetwork releases the failed target and policy`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "URNETWORK", urNetworkTermsAccepted = true)
            urNetworkSnapshot = urNetworkSnapshot.copy(
                state = UrnetworkDesktopConnection.State.FAILED,
                cleanupPending = true,
            )
            assertTrue(selectManualEngine("OPERA") { error("Switch must wait for an explicit click") })
            fun power() = homeModel(DesktopHomeAccess.Standard, null).powerAction()
            assertEquals(DesktopPowerAction.STOP_OTHER, power())
            urNetworkSnapshot = urNetworkSnapshot.copy(cleanupPending = false)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(reservedEngineIds = listOf("urnetwork"))
            assertEquals(DesktopPowerAction.STOP_OTHER, power())
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(reservedEngineIds = emptyList())
            assertEquals(DesktopPowerAction.START, power())
            assertEquals("OPERA", homeModel(DesktopHomeAccess.Standard, null).controls.uiSelectedEngineId)
            homeFailureCleanupComplete = true
            urNetworkSnapshot = urNetworkSnapshot.copy(cleanupPending = true)
            assertEquals(DesktopPowerAction.STOP_OTHER, power())
        }
    }

    @Test
    fun `changing selection keeps failed session available for cleanup before retry`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "OPERA")
            homeDismissedFailure = true
            connectionSnapshot = connectionSnapshot.copy(state = State.FAILED)
            var model = homeModel(DesktopHomeAccess.Standard, null)
            assertEquals("OPERA", model.controls.uiSelectedEngineId)
            assertEquals(State.FAILED, model.session.connection.snapshot.state)
            assertEquals(DesktopPowerAction.STOP, model.powerAction())

            connectionSnapshot = connectionSnapshot.copy(state = State.STOPPED)
            fptnSnapshot = fptnSnapshot.copy(state = State.FAILED)
            model = homeModel(DesktopHomeAccess.Failed, null)
            assertEquals("OPERA", model.controls.uiSelectedEngineId)
            assertEquals(DesktopPowerAction.STOP_OTHER, model.powerAction())

            homeFailureCleanupComplete = true
            model = homeModel(DesktopHomeAccess.Standard, null)
            assertEquals(DesktopPowerAction.START, model.powerAction())
        }
    }
}
