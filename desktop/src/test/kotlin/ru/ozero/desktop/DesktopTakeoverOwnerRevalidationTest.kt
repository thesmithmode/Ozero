package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class DesktopTakeoverOwnerRevalidationTest {
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
    private val session = PolicySession(policy, "opera", "1.1.1.1")
    private val replacement = PolicySession(policy, "opera", "1.1.1.1")
    private val verified = DesktopProxyConnection.Snapshot(State.VERIFIED, false, false, "opera", null)

    @Test
    fun `policy ownership is resolved from the current policy session`() {
        assertNull(takeoverOwner(null, null))
        assertEquals("policy:opera", takeoverOwner(null, "policy:opera"))
        assertNull(takeoverOwner("policy:opera", null))
        assertEquals("policy:other", takeoverOwner("policy:opera", "policy:other"))
        assertEquals("singbox", takeoverOwner("singbox", "policy:opera"))
    }

    @Test
    fun `legacy owner is checked without reading policy state`() {
        val unexpected = { error("Unexpected policy access") }
        assertTrue(isCurrentTakeoverOwner("singbox", null, "singbox", unexpected, unexpected))
        assertFalse(isCurrentTakeoverOwner("singbox", null, null, unexpected, unexpected))
        assertFalse(isCurrentTakeoverOwner("singbox", null, "warp", unexpected, unexpected))
    }

    @Test
    fun `policy owner is rechecked before and after the snapshot`() {
        fun checkOwner(
            visibleOwner: String?,
            current: () -> PolicySession?,
            snapshot: () -> DesktopProxyConnection.Snapshot,
        ) = isCurrentTakeoverOwner("policy:opera", session, visibleOwner, current, snapshot)

        assertFalse(checkOwner("warp", { error("Unexpected session access") }) { error("Unexpected snapshot") })
        assertFalse(checkOwner(null, { replacement }) { error("Unexpected snapshot") })
        assertTrue(checkOwner("policy:opera", { session }) { verified })
        assertTrue(checkOwner(null, { session }) { verified })
        assertFalse(checkOwner("policy:opera", { session }) { verified.copy(operationPending = true) })
        var current = session
        assertFalse(
            checkOwner("policy:opera", { current }) {
                current = replacement
                verified
            },
        )
    }

    @Test
    fun `policy stop is rejected when the snapshot no longer proves the same active engine`() {
        val unsafe = listOf(
            verified.copy(engineId = "other"),
            verified.copy(disconnecting = true),
            verified.copy(state = State.STOPPING),
            verified.copy(state = State.STOPPED),
        )
        for (snapshot in unsafe) {
            assertFalse(isCurrentTakeoverOwner("policy:opera", session, null, { session }, { snapshot }))
        }
    }

    @Test
    fun `unverified policy needs a verified session or matching startup baseline`() {
        val unverified = verified.copy(state = State.ACTIVE_UNVERIFIED)
        val baseline = DesktopTakeoverBaseline("policy:opera", session, emptySet())
        fun check(verifiedSession: PolicySession?, currentBaseline: DesktopTakeoverBaseline?) =
            isCurrentTakeoverOwner(
                "policy:opera", session, null, { session }, { unverified }, verifiedSession, currentBaseline,
            )
        assertFalse(check(null, null))
        assertFalse(check(replacement, null))
        assertTrue(check(session, null))
        assertTrue(check(null, baseline))
        assertFalse(check(null, DesktopTakeoverBaseline("policy:opera", replacement, emptySet())))
    }
}
