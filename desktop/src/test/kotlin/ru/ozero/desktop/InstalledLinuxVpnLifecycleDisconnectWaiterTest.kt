package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class InstalledLinuxVpnLifecycleDisconnectWaiterTest {
    @Test
    fun `disconnect waiter handles immediate and eventual stop`() {
        val stopped = snapshot(DesktopVpnController.State.STOPPED)
        InstalledLinuxVpnLifecycleSmoke.awaitDisconnected({ stopped }, timeoutMillis = 50, sleep = {})

        var reads = 0
        InstalledLinuxVpnLifecycleSmoke.awaitDisconnected(
            snapshotProvider = {
                reads++
                if (reads == 1) {
                    snapshot(DesktopVpnController.State.STOPPING, operationPending = true)
                } else {
                    stopped
                }
            },
            timeoutMillis = 50,
            sleep = {},
        )
        assertEquals(2, reads)
    }

    @Test
    fun `disconnect waiter matrix requires both a stopped state and completed operation`() {
        val sequences = listOf(
            listOf(
                snapshot(DesktopVpnController.State.STOPPED, operationPending = true),
                snapshot(DesktopVpnController.State.STOPPED),
            ),
            listOf(
                snapshot(
                    DesktopVpnController.State.FAILED,
                    operationPending = true,
                    errorMessage = "transient cancellation state",
                ),
                snapshot(DesktopVpnController.State.STOPPING, operationPending = false),
                snapshot(DesktopVpnController.State.STOPPED),
            ),
            listOf(
                snapshot(DesktopVpnController.State.ACTIVE_UNVERIFIED, operationPending = true),
                snapshot(DesktopVpnController.State.STOPPED),
            ),
        )

        sequences.forEach { sequence ->
            var reads = 0
            InstalledLinuxVpnLifecycleSmoke.awaitDisconnected(
                snapshotProvider = { sequence[reads.coerceAtMost(sequence.lastIndex)].also { reads++ } },
                timeoutMillis = 50,
                sleep = {},
            )
            assertEquals(sequence.size, reads, "Expected every nonterminal status to be polled: $sequence")
        }
    }

    @Test
    fun `disconnect waiter fails on terminal failure and timeout`() {
        val cleanupCause = ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException(
            "controlled cleanup failure", errorCode = "DNS_REDIRECT_FAILED",
        )
        val terminal = snapshot(
            DesktopVpnController.State.FAILED,
            operationPending = false,
            errorMessage = "cleanup failed",
        ).copy(diagnosticFailure = cleanupCause)
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.awaitDisconnected({ terminal }, timeoutMillis = 50, sleep = {})
        }
        assertTrue(failure.message.orEmpty().contains("cleanup failed"))
        assertSame(cleanupCause, failure.cause)

        val timeout = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.awaitDisconnected(
                snapshotProvider = { snapshot(DesktopVpnController.State.ACTIVE_UNVERIFIED) },
                timeoutMillis = 0,
                sleep = {},
            )
        }
        assertTrue(timeout.message.orEmpty().contains("did not reach STOPPED"))
    }

    private fun snapshot(
        state: DesktopVpnController.State,
        operationPending: Boolean = false,
        errorMessage: String? = null,
    ) = SingboxDesktopConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        disconnecting = operationPending,
        errorMessage = errorMessage,
    )
}
