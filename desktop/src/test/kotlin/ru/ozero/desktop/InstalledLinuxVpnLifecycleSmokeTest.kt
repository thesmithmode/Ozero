package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class InstalledLinuxVpnLifecycleSmokeTest {
    @Test
    fun `disconnect failure is terminal only after asynchronous cleanup completes`() {
        val pendingFailure = snapshot(DesktopVpnController.State.FAILED, operationPending = true)
        val completedFailure = snapshot(DesktopVpnController.State.FAILED, operationPending = false)
        val stopped = snapshot(DesktopVpnController.State.STOPPED, operationPending = false)

        assertFalse(InstalledLinuxVpnLifecycleSmoke.isTerminalDisconnectFailure(pendingFailure))
        assertTrue(InstalledLinuxVpnLifecycleSmoke.isTerminalDisconnectFailure(completedFailure))
        assertFalse(InstalledLinuxVpnLifecycleSmoke.isTerminalDisconnectFailure(stopped))
    }

    private fun snapshot(
        state: DesktopVpnController.State,
        operationPending: Boolean,
    ) = SingboxDesktopConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        disconnecting = operationPending,
        errorMessage = null,
    )
}
