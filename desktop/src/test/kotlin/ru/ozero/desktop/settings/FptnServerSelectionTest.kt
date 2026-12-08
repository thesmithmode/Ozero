package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnServerSelectionTest {
    @Test
    fun `server selection is enabled only while stopped without a pending operation`() {
        assertTrue(canSelectFptnServer(DesktopVpnController.State.STOPPED, operationPending = false))
        assertFalse(canSelectFptnServer(DesktopVpnController.State.STOPPED, operationPending = true))
        assertFalse(canSelectFptnServer(DesktopVpnController.State.ACTIVE_UNVERIFIED, operationPending = false))
        assertFalse(canSelectFptnServer(DesktopVpnController.State.VERIFIED, operationPending = false))
    }
}
