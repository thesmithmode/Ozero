package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopVpnTakeoverOwnerTest : MainDesktopActionFixture() {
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
