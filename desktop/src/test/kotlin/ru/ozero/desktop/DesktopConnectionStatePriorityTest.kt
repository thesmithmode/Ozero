package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopConnectionStatePriorityTest {
    @Test
    fun `verified engine state wins over simultaneous pending operations`() {
        val result = desktopHomeBackdropState(
            singbox = singbox(DesktopVpnController.State.VERIFIED, operationPending = true),
            warp = warp(DesktopWarpConnection.State.STARTING, operationPending = true),
            proxy = proxy(DesktopVpnController.State.STOPPING, operationPending = true),
            byeDpi = DesktopVpnController.State.STARTING,
        )

        assertEquals(OzeroDesktopBackdropState.Connected, result)
        assertEquals(
            DesktopPowerDiscState.Connected,
            DesktopVpnController.State.VERIFIED.toDesktopPowerDiscState(operationPending = true),
        )
        assertEquals(
            DesktopPowerDiscState.Off,
            DesktopVpnController.State.VERIFIED.toDesktopPowerDiscState(operationPending = true, disconnecting = true),
        )
    }

    @Test
    fun `connection status prefers disconnecting over pending and pending over controller state`() {
        assertEquals(
            "Отключение…",
            connectionStatusText(
                singbox(DesktopVpnController.State.STARTING, operationPending = true, disconnecting = true),
            ),
        )
        assertEquals(
            "Подключение…",
            connectionStatusText(singbox(DesktopVpnController.State.FAILED, operationPending = true)),
        )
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
        operationPending: Boolean,
    ) = DesktopWarpConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        errorMessage = null,
        activeProfileName = null,
        peerHandshakeConfirmed = false,
        receivedBytes = null,
        sentBytes = null,
    )

    private fun proxy(
        state: DesktopVpnController.State,
        operationPending: Boolean,
    ) = DesktopProxyConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        disconnecting = false,
        engineId = null,
        errorMessage = null,
    )
}
