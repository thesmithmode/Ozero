package ru.ozero.desktop

import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

    @Test
    fun `started unverified session yields to a newly confirmed VPN`() = runBlocking {
        val baseline = DesktopTakeoverBaseline("policy:MASQUE", session, emptySet())
        val foreign = DesktopVpnRouteOwner("tun-other", "Other VPN")
        var yielded = 0
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { setOf(foreign) },
            pause = {},
            isCurrentOwner = { policyTakeoverOwner(unverified, session, null, baseline) == baseline.owner },
            onTakeover = { yielded++ },
            baseline = baseline.routes,
        )

        monitor.onNetworkChange()
        monitor.onNetworkChange()
        assertEquals(1, yielded)
    }

    @Test
    fun `unverified takeover requires the current session and matching baseline`() {
        val replacement = PolicySession(policy, "MASQUE", "1.1.1.1")
        val baseline = DesktopTakeoverBaseline("policy:MASQUE", session, emptySet())
        assertEquals("policy:MASQUE", policyTakeoverOwner(unverified, session, null, baseline))
        assertNull(policyTakeoverOwner(unverified, replacement, null, baseline))
        val wrongOwner = DesktopTakeoverBaseline("policy:WARP", session, emptySet())
        assertNull(policyTakeoverOwner(unverified, session, null, wrongOwner))
        assertNull(policyTakeoverOwner(unverified.copy(operationPending = true), session, null, baseline))
        assertNull(policyTakeoverOwner(unverified.copy(disconnecting = true), session, null, baseline))
    }

    @Test
    fun `replacement during route confirmation does not stop the replacement`() = runBlocking {
        val baseline = DesktopTakeoverBaseline("policy:MASQUE", session, emptySet())
        val replacement = PolicySession(policy, "MASQUE", "1.1.1.1")
        var current = session
        var yielded = false
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { setOf(DesktopVpnRouteOwner("tun-other", "Other VPN")) },
            pause = { current = replacement },
            isCurrentOwner = { policyTakeoverOwner(unverified, current, null, baseline) != null },
            onTakeover = { yielded = true },
            baseline = baseline.routes,
        )

        monitor.onNetworkChange()
        assertFalse(yielded)
    }
}

@OptIn(ExperimentalTestApi::class)
internal class DesktopTakeoverBaselinePublicationTest : MainDesktopActionFixture() {
    @Test
    fun `publishing the baseline updates composition and preserves session identity`() = runComposeUiTest {
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val session = PolicySession(policy, "MASQUE", "1.1.1.1")
        val replacement = PolicySession(policy, "MASQUE", "1.1.1.1")
        val snapshot = DesktopProxyConnection.Snapshot(State.ACTIVE_UNVERIFIED, false, false, "MASQUE", null)
        val source = desktop.takeoverBaseline
        setContent {
            val baseline by source.collectAsState()
            Text(policyTakeoverOwner(snapshot, session, null, baseline) ?: "unarmed")
        }
        onNodeWithText("unarmed").assertExists()
        runOnIdle { source.value = DesktopTakeoverBaseline("policy:MASQUE", replacement, emptySet()) }
        onNodeWithText("unarmed").assertExists()
        runOnIdle { source.value = DesktopTakeoverBaseline("policy:MASQUE", session, emptySet()) }
        onNodeWithText("policy:MASQUE").assertExists()
    }
}
