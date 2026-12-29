package ru.ozero.desktop.vpn.windows.service

import java.util.UUID

internal class WindowsBrokerAutoGuard(
    private val pipeFactory: () -> WindowsBrokerPipe,
    private val active: (UUID) -> WindowsBrokerLease?,
) : WindowsAutoGuardBroker {
    override fun transfer(id: UUID) {
        val lease = active(id)
        if (lease != null) {
            lease.transferToGuard()
        } else {
            guardExchange(WindowsNetworkBrokerProtocol.Request.TransferHevToGuard(UUID.randomUUID(), id))
        }
    }

    override fun stopHev(id: UUID) {
        val lease = active(id)
        if (lease != null) {
            lease.close()
        } else {
            val connection = pipeFactory()
            try {
                check(connection.stop(WindowsNetworkBrokerProtocol.Request.Stop(UUID.randomUUID(), id))) {
                    "Windows network service rejected the stop request"
                }
            } finally {
                connection.close()
            }
        }
    }

    override fun stopGuard(id: UUID) = guardExchange(
        WindowsNetworkBrokerProtocol.Request.StopHevGuard(UUID.randomUUID(), id),
    )

    private fun guardExchange(request: WindowsNetworkBrokerProtocol.Request) {
        val connection = pipeFactory()
        try {
            connection.exchange(request)
        } finally {
            connection.close()
        }
    }
}
