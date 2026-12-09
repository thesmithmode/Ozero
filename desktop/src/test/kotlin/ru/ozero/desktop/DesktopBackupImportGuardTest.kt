package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopBackupImportGuardTest {
    @Test
    fun `every non-stopped URnetwork state blocks backup import`() {
        UrnetworkDesktopConnection.State.entries
            .filter { it != UrnetworkDesktopConnection.State.STOPPED }
            .forEach { state ->
                assertTrue(
                    desktopBackupImportBlocked(
                        vpnStates = emptyList(),
                        operationPending = false,
                        warpSessionPresent = false,
                        urNetworkState = state,
                    ),
                    state.name,
                )
            }
    }

    @Test
    fun `all stopped session owners allow backup import`() {
        assertFalse(
            desktopBackupImportBlocked(
                vpnStates = listOf(
                    DesktopVpnController.State.STOPPED,
                    DesktopVpnController.State.STOPPED,
                ),
                operationPending = false,
                warpSessionPresent = false,
                urNetworkState = UrnetworkDesktopConnection.State.STOPPED,
            ),
        )
    }

    @Test
    fun `existing VPN states and pending operations still block backup import`() {
        val stoppedUrNetwork = UrnetworkDesktopConnection.State.STOPPED

        assertTrue(
            desktopBackupImportBlocked(
                vpnStates = listOf(DesktopVpnController.State.VERIFIED),
                operationPending = false,
                warpSessionPresent = false,
                urNetworkState = stoppedUrNetwork,
            ),
        )
        assertTrue(
            desktopBackupImportBlocked(
                vpnStates = emptyList(),
                operationPending = true,
                warpSessionPresent = false,
                urNetworkState = stoppedUrNetwork,
            ),
        )
        assertTrue(
            desktopBackupImportBlocked(
                vpnStates = emptyList(),
                operationPending = false,
                warpSessionPresent = true,
                urNetworkState = stoppedUrNetwork,
            ),
        )
    }
}
