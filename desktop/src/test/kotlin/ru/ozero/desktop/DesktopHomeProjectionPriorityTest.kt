package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class DesktopHomeProjectionPriorityTest {
    @Test
    fun `access presentation takes priority over an already verified transport`() {
        val verified = DesktopVpnController.State.VERIFIED
        val sink = SingboxDesktopConnection.Snapshot(verified, false, false, null)
        val warp = DesktopWarpConnection.Snapshot(
            DesktopWarpConnection.State.VERIFIED, false, null, null, false, null, null,
        )
        val proxy = DesktopProxyConnection.Snapshot(verified, false, false, null, null)
        val outcomes = listOf(
            Triple(DesktopHomeAccess.Standard, OzeroDesktopBackdropState.Connected, "Подключено"),
            Triple(DesktopHomeAccess.Local, OzeroDesktopBackdropState.Connecting, "Подключение…"),
            Triple(DesktopHomeAccess.Checking, OzeroDesktopBackdropState.Connecting, "Подключение…"),
            Triple(DesktopHomeAccess.Recovering, OzeroDesktopBackdropState.Connecting, "Переподключение…"),
            Triple(DesktopHomeAccess.RecoveryExhausted, OzeroDesktopBackdropState.Off, "Ошибка"),
            Triple(DesktopHomeAccess.Confirmed, OzeroDesktopBackdropState.Connected, "Подключено"),
            Triple(DesktopHomeAccess.Unconfirmed, OzeroDesktopBackdropState.Connecting, "Подключение…"),
            Triple(DesktopHomeAccess.Failed, OzeroDesktopBackdropState.Off, "Ошибка"),
        )
        for ((access, backdrop, status) in outcomes) {
            assertEquals(backdrop, desktopHomeBackdropState(sink, warp, proxy, verified, access), access.name)
            assertEquals(status, homeDesktopConnectionStatus(sink, "Opera", verified, false, access), access.name)
            val warpStatus = if (access == DesktopHomeAccess.Checking || access == DesktopHomeAccess.Unconfirmed) {
                "Подключение к WARP…"
            } else {
                status
            }
            assertEquals(warpStatus, homeDesktopConnectionStatus(sink, "WARP", verified, false, access), access.name)
        }
    }

    @Test
    fun `confirmed metadata prefers current session legacy only for its engine`() {
        val session = DesktopPolicyRuntime.PolicySession(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), "WARP", "1.1.1.1",
        )
        val legacyInfo = DesktopIpInfo("192.0.2.1", null, null, null)
        val evidenceInfo = DesktopIpInfo("192.0.2.2", null, null, null)
        val evidence = LinuxPolicyProbeResult.Verified(evidenceInfo)
        val legacy = DesktopConnectionIpMetadata("WARP", legacyInfo, session = session)
        assertEquals(legacy, desktopHomeIpMetadata(DesktopHomeAccess.Confirmed, "WARP", evidence, legacy, session))
        assertEquals(
            DesktopConnectionIpMetadata("WARP", evidenceInfo, session = session),
            desktopHomeIpMetadata(
                DesktopHomeAccess.Confirmed, "WARP", evidence, legacy.copy(engineId = "FPTN"), session,
            ),
        )
    }

    @Test
    fun `other session stopping takes priority over pending connection`() {
        val snapshot = SingboxDesktopConnection.Snapshot(DesktopVpnController.State.VERIFIED, false, false, null)
        assertEquals(
            "Отключение…",
            homeDesktopConnectionStatus(
                snapshot, "WARP", DesktopVpnController.State.STOPPING, true, DesktopHomeAccess.Standard,
            ),
        )
    }
}
