package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopVpnTakeoverOwnerTest : MainDesktopActionFixture() {
    @Test
    fun `ownership falls through settled sessions in priority order`() {
        with(desktop) {
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                engineId = "singbox", state = State.VERIFIED, operationPending = false,
            )
            connectionSnapshot = connectionSnapshot.copy(state = State.VERIFIED, operationPending = false)
            warpConnectionSnapshot = warpConnectionSnapshot.copy(
                state = DesktopWarpConnection.State.VERIFIED, operationPending = false,
            )
            fptnSnapshot = fptnSnapshot.copy(state = State.VERIFIED, operationPending = false)
            byeDpiState = State.VERIFIED
            byeDpiOperationPending = false
            urNetworkSnapshot = urNetworkSnapshot.copy(state = UrnetworkDesktopConnection.State.VERIFIED)

            assertEquals("policy:singbox", verifiedConnectionOwner())
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(operationPending = true)
            assertEquals("singbox", verifiedConnectionOwner())
            connectionSnapshot = connectionSnapshot.copy(operationPending = true)
            assertEquals("warp", verifiedConnectionOwner())
            warpConnectionSnapshot = warpConnectionSnapshot.copy(operationPending = true)
            assertEquals("fptn", verifiedConnectionOwner())
            fptnSnapshot = fptnSnapshot.copy(operationPending = true)
            assertEquals("byedpi", verifiedConnectionOwner())
            byeDpiOperationPending = true
            assertEquals("urnetwork", verifiedConnectionOwner())
            urNetworkSnapshot = urNetworkSnapshot.copy(state = UrnetworkDesktopConnection.State.STOPPED)
            assertNull(verifiedConnectionOwner())
        }
    }

    @Test
    fun `only verified sessions without pending operations own the connection`() {
        with(desktop) {
            for (state in State.entries) {
                connectionSnapshot = connectionSnapshot.copy(state = state, operationPending = false)
                assertEquals(if (state == State.VERIFIED) "singbox" else null, verifiedConnectionOwner())
                connectionSnapshot = connectionSnapshot.copy(operationPending = true)
                assertNull(verifiedConnectionOwner())
            }
            connectionSnapshot = connectionSnapshot.copy(state = State.STOPPED, operationPending = false)
            for (state in DesktopWarpConnection.State.entries) {
                warpConnectionSnapshot = warpConnectionSnapshot.copy(state = state, operationPending = false)
                assertEquals(
                    if (state == DesktopWarpConnection.State.VERIFIED) "warp" else null,
                    verifiedConnectionOwner(),
                )
                warpConnectionSnapshot = warpConnectionSnapshot.copy(operationPending = true)
                assertNull(verifiedConnectionOwner())
            }
            warpConnectionSnapshot = warpConnectionSnapshot.copy(state = DesktopWarpConnection.State.STOPPED)
            for (state in State.entries) {
                fptnSnapshot = fptnSnapshot.copy(state = state, operationPending = false)
                assertEquals(if (state == State.VERIFIED) "fptn" else null, verifiedConnectionOwner())
                fptnSnapshot = fptnSnapshot.copy(operationPending = true)
                assertNull(verifiedConnectionOwner())
            }
            fptnSnapshot = fptnSnapshot.copy(state = State.STOPPED)
            for (state in UrnetworkDesktopConnection.State.entries) {
                urNetworkSnapshot = urNetworkSnapshot.copy(state = state)
                assertEquals(
                    if (state == UrnetworkDesktopConnection.State.VERIFIED) "urnetwork" else null,
                    verifiedConnectionOwner(),
                )
            }
        }
    }

    @Test
    fun `policy ownership requires a settled verified session and takes precedence`() {
        with(desktop) {
            connectionSnapshot = connectionSnapshot.copy(state = State.VERIFIED, operationPending = false)
            for (state in State.entries) {
                proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                    engineId = "singbox",
                    state = state,
                    operationPending = false,
                )
                assertEquals(
                    if (state == State.VERIFIED) "policy:singbox" else "singbox",
                    verifiedConnectionOwner(),
                )
                proxyConnectionSnapshot = proxyConnectionSnapshot.copy(operationPending = true)
                assertEquals("singbox", verifiedConnectionOwner())
            }
        }
    }

    @Test
    fun `standalone ByeDPI is tracked only when verified and policy takes precedence`() {
        with(desktop) {
            byeDpiState = State.VERIFIED
            byeDpiOperationPending = true
            assertNull(verifiedConnectionOwner())
            byeDpiOperationPending = false
            assertEquals("byedpi", verifiedConnectionOwner())
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                engineId = "byedpi-singbox",
                state = State.VERIFIED,
                operationPending = false,
            )
            assertEquals("policy:byedpi-singbox", verifiedConnectionOwner())
        }
    }
}
