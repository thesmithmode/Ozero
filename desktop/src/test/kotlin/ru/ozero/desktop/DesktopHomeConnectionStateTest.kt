package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyNetworkRecovery
import ru.ozero.desktop.engines.singbox.PolicyRevisionProof
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopHomeConnectionStateTest {
    @Test
    fun `network recovery presentation is restricted to active owner and current evidence`() {
        val policy = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy(
            ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE,
            emptyList(),
        )
        val evidence = LinuxPolicyProbeResult.Unavailable("offline")
        for (engine in listOf("warp", "fptn", "urnetwork", "singbox", "opera", "masque", "gfvpn", "byedpi")) {
            val session = DesktopPolicyRuntime.PolicySession(policy, engine, "1.1.1.1")
            session.evidence = DesktopPolicyRuntime.PolicySession.Evidence(1, evidence)
            val active = proxy(DesktopVpnController.State.ACTIVE_UNVERIFIED).copy(engineId = engine)
            session.networkRecovery = PolicyNetworkRecovery.RECOVERING
            assertEquals(DesktopHomeAccess.Recovering, desktopPolicyRecoveryAccess(active, session, evidence))
            assertEquals(null, desktopPolicyRecoveryAccess(active.copy(engineId = "other"), session, evidence))
            assertEquals(
                null,
                desktopPolicyRecoveryAccess(active, session, LinuxPolicyProbeResult.Unavailable("offline")),
            )
            assertEquals(null, desktopPolicyRecoveryAccess(active.copy(disconnecting = true), session, evidence))
            session.networkRecovery = PolicyNetworkRecovery.EXHAUSTED
            assertEquals(DesktopHomeAccess.RecoveryExhausted, desktopPolicyRecoveryAccess(active, session, evidence))
            session.networkRecovery = PolicyNetworkRecovery.NONE
            assertEquals(null, desktopPolicyRecoveryAccess(active, session, evidence))
        }
        assertEquals(
            DesktopPowerDiscState.Connecting,
            DesktopHomeAccess.Recovering.powerState(DesktopPowerDiscState.Connected),
        )
        assertEquals(
            DesktopPowerDiscState.Off,
            DesktopHomeAccess.RecoveryExhausted.powerState(DesktopPowerDiscState.Connected),
        )
    }

    @Test
    fun `guarded IP metadata belongs to the current proof including loading`() {
        val policy = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy(
            ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE,
            emptyList(),
        )
        val session = DesktopPolicyRuntime.PolicySession(
            policy, "MASQUE", "1.1.1.1", PolicyRevisionProof(listOf({ "revision" }), true),
        )
        val info = DesktopIpInfo("192.0.2.1", null, null, null)
        val verified = LinuxPolicyProbeResult.Verified(info)
        session.evidence = DesktopPolicyRuntime.PolicySession.Evidence(1, verified)
        val loading = DesktopConnectionIpMetadata(
            "MASQUE", null, loading = true, session = session, proofGeneration = 1,
        )
        assertEquals(
            loading,
            desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "MASQUE", verified, loading, session),
        )
        session.evidence = DesktopPolicyRuntime.PolicySession.Evidence(2, verified)
        val current = DesktopConnectionIpMetadata("MASQUE", info, session = session)
        assertEquals(current, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "MASQUE", verified, loading, session))
        val stale = DesktopConnectionIpMetadata(
            "MASQUE", DesktopIpInfo("192.0.2.2", null, null, null), session = session, proofGeneration = 1,
        )
        assertEquals(current, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "MASQUE", verified, stale, session))
    }

    @Test
    fun `manual connections keep verified exit cards for every policy engine`() {
        val policy = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy(
            ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE,
            emptyList(),
        )
        val info = DesktopIpInfo("192.0.2.1", null, null, null)
        val evidence = LinuxPolicyProbeResult.Verified(info)
        val engines = listOf("WARP", "FPTN", "URNETWORK", "SINGBOX", "OPERA", "MASQUE", "GFVPN")
        for (engine in engines) {
            val policyId = checkNotNull(DesktopEngineSessionVerifier.policyEngineIdForAttempt(engine))
            val session = DesktopPolicyRuntime.PolicySession(policy, policyId, "1.1.1.1")
            val snapshot = proxy(DesktopVpnController.State.VERIFIED).copy(engineId = policyId)
            val access = desktopHomeAccess(snapshot, DesktopVpnController.State.STOPPED, true, evidence)
            assertEquals(DesktopHomeAccess.Confirmed, access, engine)
            assertEquals(
                DesktopConnectionIpMetadata(engine, info, session = session),
                desktopHomeIpMetadata(access, engine, evidence, null, session),
                engine,
            )
        }
    }

    @Test
    fun `IP refresh belongs to the exact verified session even on same engine reconnect`() {
        val policy = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy(
            ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE,
            emptyList(),
        )
        val old = ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession(policy, "WARP", "1.1.1.1")
        val current = ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession(policy, "WARP", "1.1.1.1")
        val info = DesktopIpInfo("192.0.2.1", null, null, null)
        val evidence = LinuxPolicyProbeResult.Verified(info)
        val loading = DesktopConnectionIpMetadata("WARP", null, loading = true, session = current)
        assertEquals(loading, desktopHomeIpMetadata(DesktopHomeAccess.Checking, "WARP", null, null, current))
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Checking, "FPTN", null, null, current))
        assertEquals(loading, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "WARP", evidence, loading, current))
        assertEquals(
            DesktopConnectionIpMetadata("WARP", info, session = old),
            desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "WARP", evidence, loading, old),
        )
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Unconfirmed, "WARP", evidence, loading, current))
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "FPTN", evidence, loading, current))
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "WARP", evidence, loading))
        val chained = ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession(
            policy, "byedpi-singbox", "1.1.1.1",
        )
        val refreshed = DesktopConnectionIpMetadata("byedpi-singbox", info, session = chained)
        assertEquals(
            refreshed,
            desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "byedpi-singbox", evidence, refreshed, chained),
        )
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "BYEDPI", evidence, refreshed, chained))
        assertEquals(
            refreshed, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "SINGBOX", evidence, refreshed, chained),
        )
        assertEquals(
            DesktopConnectionIpMetadata("byedpi-singbox", null, loading = true, session = chained),
            desktopHomeIpMetadata(DesktopHomeAccess.Checking, "byedpi-singbox", null, null, chained),
        )
    }

    @Test
    fun `URnetwork transport alone remains unverified on the home screen`() {
        val expected = mapOf(
            UrnetworkDesktopConnection.State.STOPPED to DesktopVpnController.State.STOPPED,
            UrnetworkDesktopConnection.State.STARTING to DesktopVpnController.State.STARTING,
            UrnetworkDesktopConnection.State.CONNECTED to DesktopVpnController.State.ACTIVE_UNVERIFIED,
            UrnetworkDesktopConnection.State.VERIFIED to DesktopVpnController.State.VERIFIED,
            UrnetworkDesktopConnection.State.STOPPING to DesktopVpnController.State.STOPPING,
            UrnetworkDesktopConnection.State.FAILED to DesktopVpnController.State.FAILED,
        )
        assertEquals(expected, UrnetworkDesktopConnection.State.entries.associateWith { it.toVpnControllerState() })
    }

    @Test
    fun `backdrop stays connecting until any engine is verified`() {
        val singbox = singbox(DesktopVpnController.State.STARTING)
        val warp = warp(DesktopWarpConnection.State.ACTIVE_UNVERIFIED)

        val result = desktopHomeBackdropState(
            singbox = singbox,
            warp = warp,
            proxy = proxy(DesktopVpnController.State.STOPPED),
            byeDpi = DesktopVpnController.State.STOPPED,
        )

        assertEquals(OzeroDesktopBackdropState.Connecting, result)
        listOf(
            desktopHomeBackdropState(
                singbox = singbox(DesktopVpnController.State.VERIFIED),
                warp = warp(DesktopWarpConnection.State.STOPPED),
                proxy = proxy(DesktopVpnController.State.STOPPED),
                byeDpi = DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox = singbox(DesktopVpnController.State.STOPPED),
                warp = warp(DesktopWarpConnection.State.STOPPED),
                proxy = proxy(DesktopVpnController.State.VERIFIED),
                byeDpi = DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox = singbox(DesktopVpnController.State.STOPPED),
                warp = warp(DesktopWarpConnection.State.VERIFIED),
                proxy = proxy(DesktopVpnController.State.STOPPED),
                byeDpi = DesktopVpnController.State.VERIFIED,
            ),
        ).forEach { assertEquals(OzeroDesktopBackdropState.Connected, it) }
        assertEquals(
            OzeroDesktopBackdropState.Connecting,
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
            ),
        )
    }

    @Test
    fun `backdrop shows connecting for pending proxy while every engine is stopped`() {
        val result = desktopHomeBackdropState(
            singbox = singbox(DesktopVpnController.State.STOPPED),
            warp = warp(DesktopWarpConnection.State.STOPPED),
            proxy = proxy(DesktopVpnController.State.STOPPED, operationPending = true),
            byeDpi = DesktopVpnController.State.STOPPED,
        )

        assertEquals(OzeroDesktopBackdropState.Connecting, result)
        val pendingStates = listOf(
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.STARTING,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.STARTING),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.STARTING),
                DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STARTING),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED, operationPending = true),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.STOPPED, operationPending = true),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.STOPPED,
            ),
        )
        pendingStates.forEach { assertEquals(OzeroDesktopBackdropState.Connecting, it) }
    }

    @Test
    fun `backdrop is off only when all engine states are stopped`() {
        val result = desktopHomeBackdropState(
            singbox = singbox(DesktopVpnController.State.STOPPED),
            warp = warp(DesktopWarpConnection.State.STOPPED),
            proxy = proxy(DesktopVpnController.State.STOPPED),
            byeDpi = DesktopVpnController.State.STOPPED,
        )

        assertEquals(OzeroDesktopBackdropState.Off, result)
    }

    @Test
    fun `failed sessions render off after their startup operation finishes`() {
        val failedStates = listOf(
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.FAILED),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.FAILED),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.FAILED),
                DesktopVpnController.State.STOPPED,
            ),
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.STOPPED),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(DesktopVpnController.State.STOPPED),
                DesktopVpnController.State.FAILED,
            ),
        )

        failedStates.forEach { assertEquals(OzeroDesktopBackdropState.Off, it) }
        assertEquals(DesktopPowerDiscState.Off, DesktopVpnController.State.FAILED.toDesktopPowerDiscState())
    }

    @Test
    fun `singbox home state prioritizes active then connecting and exposes status text`() {
        val checking = singbox(DesktopVpnController.State.ACTIVE_UNVERIFIED)
        val connected = singbox(DesktopVpnController.State.VERIFIED)
        val connecting = singbox(DesktopVpnController.State.STOPPED, operationPending = true)
        val failed = singbox(DesktopVpnController.State.FAILED)

        assertEquals(DesktopPowerDiscState.Connecting, checking.powerDiscState())
        assertEquals(DesktopPowerDiscState.Connected, connected.powerDiscState())
        assertEquals(DesktopPowerDiscState.Connecting, connecting.powerDiscState())
        assertEquals(
            DesktopPowerDiscState.Off,
            singbox(DesktopVpnController.State.STOPPING).powerDiscState(),
        )
        assertEquals(
            DesktopPowerDiscState.Off,
            singbox(DesktopVpnController.State.STOPPED, disconnecting = true).powerDiscState(),
        )
        assertEquals(
            DesktopPowerDiscState.Off,
            DesktopVpnController.State.STOPPING.toDesktopPowerDiscState(operationPending = true),
        )
        assertEquals(
            DesktopPowerDiscState.Off,
            DesktopVpnController.State.VERIFIED.toDesktopPowerDiscState(disconnecting = true),
        )
        assertEquals(DesktopPowerDiscState.Off, singbox(DesktopVpnController.State.STOPPED).powerDiscState())
        assertEquals("Подключение…", connectionStatusText(checking))
        assertEquals("Подключено", connectionStatusText(connected))
        assertEquals("Подключение…", connectionStatusText(connecting))
        assertEquals("Подключение…", connectionStatusText(singbox(DesktopVpnController.State.STARTING)))
        assertEquals("Отключение…", connectionStatusText(singbox(DesktopVpnController.State.STOPPING)))
        assertEquals("Ошибка", connectionStatusText(failed))
        assertEquals(
            "Отключение…",
            connectionStatusText(singbox(DesktopVpnController.State.STOPPED, disconnecting = true)),
        )
    }

    @Test
    fun `warp states map to desktop controller states`() {
        val expected = mapOf(
            DesktopWarpConnection.State.STOPPED to DesktopVpnController.State.STOPPED,
            DesktopWarpConnection.State.STARTING to DesktopVpnController.State.STARTING,
            DesktopWarpConnection.State.ACTIVE_UNVERIFIED to DesktopVpnController.State.ACTIVE_UNVERIFIED,
            DesktopWarpConnection.State.VERIFIED to DesktopVpnController.State.VERIFIED,
            DesktopWarpConnection.State.STOPPING to DesktopVpnController.State.STOPPING,
            DesktopWarpConnection.State.FAILED to DesktopVpnController.State.FAILED,
        )

        expected.forEach { (warpState, controllerState) ->
            assertEquals(controllerState, warpState.toVpnControllerState())
        }
    }

    @Test
    fun `standalone ByeDPI stays neutral while a verified sing-box chain can prove external access`() {
        val verified = DesktopVpnController.State.VERIFIED
        val stopped = DesktopVpnController.State.STOPPED
        val noPolicy = proxy(stopped)
        val info = DesktopIpInfo("192.0.2.10", null, null, null)
        val evidence = LinuxPolicyProbeResult.Verified(info)
        val hev = DesktopVpnController.State.ACTIVE_UNVERIFIED
        assertEquals(DesktopHomeAccess.Unconfirmed, desktopHomeAccess(noPolicy, hev, true, null))
        assertEquals(DesktopHomeAccess.Unconfirmed, desktopHomeAccess(noPolicy, hev, false, null))
        assertEquals(DesktopHomeAccess.Standard, desktopHomeAccess(noPolicy, hev, true, null, connecting = true))
        val local = desktopHomeAccess(noPolicy, verified, true, evidence)
        assertEquals(DesktopHomeAccess.Local, local)
        assertEquals(DesktopPowerDiscState.Connecting, local.powerState(DesktopPowerDiscState.Connected))
        assertEquals(
            OzeroDesktopBackdropState.Connecting,
            desktopHomeBackdropState(
                singbox(stopped),
                warp(DesktopWarpConnection.State.STOPPED),
                noPolicy,
                verified,
                local,
            ),
        )
        val old = DesktopConnectionIpMetadata("BYEDPI", info)
        assertEquals(null, desktopHomeIpMetadata(local, "BYEDPI", evidence, old))
        val chain = proxy(verified).copy(engineId = "byedpi-singbox")
        val checked = desktopHomeAccess(chain, verified, true, evidence)
        assertEquals(DesktopHomeAccess.Confirmed, checked)
        val session = ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession(
            ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy(
                ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE,
                emptyList(),
            ),
            "byedpi-singbox",
            "1.1.1.1",
        )
        assertEquals(null, desktopHomeIpMetadata(checked, "BYEDPI", evidence, null, session))
        assertEquals(
            DesktopConnectionIpMetadata("byedpi-singbox", info, session = session),
            desktopHomeIpMetadata(checked, "byedpi-singbox", evidence, null, session),
        )
        assertEquals(DesktopPowerDiscState.Connected, checked.powerState(DesktopPowerDiscState.Connected))
    }

    @Test
    fun `stale external evidence is hidden on failure and unavailable verification is never green`() {
        val stopped = DesktopVpnController.State.STOPPED
        val old = DesktopConnectionIpMetadata("WARP", DesktopIpInfo("192.0.2.11", null, null, null))
        val failed = desktopHomeAccess(
            proxy(DesktopVpnController.State.FAILED),
            stopped,
            true,
            LinuxPolicyProbeResult.Verified(checkNotNull(old.info)),
        )
        assertEquals(DesktopHomeAccess.Failed, failed)
        assertEquals(DesktopPowerDiscState.Off, failed.powerState(DesktopPowerDiscState.Connected))
        assertEquals(null, desktopHomeIpMetadata(failed, "WARP", null, old))
        val policy = proxy(DesktopVpnController.State.VERIFIED)
        val unknown = desktopHomeAccess(policy, stopped, true, LinuxPolicyProbeResult.Unavailable("offline"))
        assertEquals(
            DesktopHomeAccess.Unconfirmed,
            desktopHomeAccess(
                proxy(DesktopVpnController.State.ACTIVE_UNVERIFIED), stopped, false,
                LinuxPolicyProbeResult.Unavailable("no probe"),
            ),
        )
        assertEquals(DesktopHomeAccess.Unconfirmed, unknown)
        assertEquals(DesktopPowerDiscState.Connecting, unknown.powerState(DesktopPowerDiscState.Connected))
        assertEquals(null, desktopHomeIpMetadata(unknown, "WARP", null, old))
        assertEquals(
            OzeroDesktopBackdropState.Connecting,
            desktopHomeBackdropState(
                singbox(stopped),
                warp(DesktopWarpConnection.State.VERIFIED),
                policy,
                stopped,
                unknown,
            ),
        )
        val legacy = desktopHomeAccess(policy, stopped, false, null)
        assertEquals(DesktopHomeAccess.Standard, legacy)
        assertEquals(null, desktopHomeIpMetadata(legacy, "warp", null, old))
    }

    @Test
    fun `failed policy overrides prior verification and pending probe states never show a connected backdrop`() {
        val stopped = DesktopVpnController.State.STOPPED
        val verifiedWarp = warp(DesktopWarpConnection.State.VERIFIED)
        val sink = singbox(stopped)
        val unchecked = proxy(DesktopVpnController.State.ACTIVE_UNVERIFIED)
        assertEquals(
            OzeroDesktopBackdropState.Off,
            desktopHomeBackdropState(sink, verifiedWarp, unchecked, stopped, DesktopHomeAccess.Failed),
        )
        assertEquals(
            OzeroDesktopBackdropState.Connecting,
            desktopHomeBackdropState(sink, verifiedWarp, unchecked, stopped, DesktopHomeAccess.Checking),
        )
        assertEquals(
            OzeroDesktopBackdropState.Connecting,
            desktopHomeBackdropState(sink, warp(DesktopWarpConnection.State.STOPPED), unchecked, stopped),
        )
        assertEquals(
            OzeroDesktopBackdropState.Connecting,
            desktopHomeBackdropState(
                singbox(DesktopVpnController.State.ACTIVE_UNVERIFIED),
                warp(DesktopWarpConnection.State.STOPPED),
                proxy(stopped),
                stopped,
            ),
        )
        assertEquals("Отключено", connectionStatusText(sink))
    }

    @Test
    fun `IP metadata is never reused for a different or missing engine`() {
        val existing = DesktopConnectionIpMetadata("WARP", DesktopIpInfo("192.0.2.11", null, null, null))
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Standard, "FPTN", null, existing))
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Standard, null, null, existing))
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Standard, "WARP", null, null))
        assertEquals(null, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "WARP", null, existing))
    }

    private fun singbox(
        state: DesktopVpnController.State,
        operationPending: Boolean = false,
        disconnecting: Boolean = false,
    ) = SingboxDesktopConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        disconnecting = disconnecting,
        errorMessage = null,
    )

    private fun warp(
        state: DesktopWarpConnection.State,
        operationPending: Boolean = false,
    ) = DesktopWarpConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        errorMessage = null,
        activeProfileName = null,
        peerHandshakeConfirmed = false,
        receivedBytes = null,
        sentBytes = null,
    )

    private fun proxy(state: DesktopVpnController.State, operationPending: Boolean = false) =
        DesktopProxyConnection.Snapshot(
            state = state,
            operationPending = operationPending,
            disconnecting = false,
            engineId = null,
            errorMessage = null,
        )
}
