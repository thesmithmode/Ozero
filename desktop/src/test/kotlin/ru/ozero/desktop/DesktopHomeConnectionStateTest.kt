package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopHomeConnectionStateTest {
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
            DesktopPowerDiscState.Connecting,
            singbox(DesktopVpnController.State.STOPPING).powerDiscState(),
        )
        assertEquals(
            DesktopPowerDiscState.Connecting,
            singbox(DesktopVpnController.State.STOPPED, disconnecting = true).powerDiscState(),
        )
        assertEquals(DesktopPowerDiscState.Off, singbox(DesktopVpnController.State.STOPPED).powerDiscState())
        assertEquals("Проверка подключения…", connectionStatusText(checking))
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
