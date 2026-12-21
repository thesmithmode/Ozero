package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class DesktopPolicyTakeoverOwnershipTest {
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
    private val session = PolicySession(policy, "MASQUE", "1.1.1.1")
    private val verified = DesktopProxyConnection.Snapshot(State.VERIFIED, false, false, "MASQUE", null)
    private val unverified = verified.copy(state = State.ACTIVE_UNVERIFIED)

    @Test
    fun `loss of proof keeps the detector baseline for the same session`() {
        val detector = DesktopVpnTakeoverDetector()
        val foreign = DesktopVpnRouteOwner("tun-other", "Other VPN")
        assertEquals("policy:MASQUE", policyTakeoverOwner(verified, session, null))
        assertNull(detector.observe(emptySet()))

        assertEquals("policy:MASQUE", policyTakeoverOwner(unverified, session, session))
        assertNull(detector.observe(setOf(foreign)))
        assertEquals(foreign, detector.observe(setOf(foreign)))
        assertEquals("policy:MASQUE", policyTakeoverOwner(verified, session, session))
    }

    @Test
    fun `unverified starts and replacement sessions cannot inherit ownership`() {
        val replacement = PolicySession(policy, "MASQUE", "1.1.1.1")
        assertNull(policyTakeoverOwner(unverified, session, null))
        assertNull(policyTakeoverOwner(unverified, replacement, session))
        assertNull(policyTakeoverOwner(verified, null, session))
        assertEquals("policy:MASQUE", policyTakeoverOwner(verified, replacement, session))
    }

    @Test
    fun `pending and mismatched sessions do not own takeover`() {
        for (state in State.entries) {
            assertNull(policyTakeoverOwner(verified.copy(state = state, operationPending = true), session, session))
            assertNull(policyTakeoverOwner(verified.copy(state = state, disconnecting = true), session, session))
        }
        assertNull(policyTakeoverOwner(verified.copy(engineId = "WARP"), session, session))
        assertNull(policyTakeoverOwner(unverified.copy(state = State.STOPPING), session, session))
    }
}
