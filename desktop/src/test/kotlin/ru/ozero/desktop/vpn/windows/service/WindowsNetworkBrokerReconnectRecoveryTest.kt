package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsNetworkBrokerReconnectRecoveryTest {
    @Test
    fun `repeated lost stop acknowledgements preserve failure and retry the same lease on trusted pipes`() {
        val leaseId = UUID.randomUUID()
        val attemptedLeaseIds = mutableListOf<UUID>()
        val pipeCloseEvents = mutableListOf<String>()
        fun pipe(name: String, result: () -> Boolean): WindowsBrokerPipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response = error("Stop uses the dedicated pipe operation")

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                attemptedLeaseIds += request.leaseId
                return result()
            }

            override fun close() {
                pipeCloseEvents += name
                if (name == "reconnected-1") throw IOException("pipe close failed")
            }
        }
        val firstPipe = pipe("initial", { throw IOException("initial stop response lost") })
        val secondPipe = pipe("reconnected-1", { throw IOException("reconnected stop response lost") })
        val finalPipe = pipe("reconnected-2", { true })
        var reconnects = 0
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(),
            firstPipe,
            leaseId,
            reconnect = {
                reconnects++
                if (reconnects == 1) secondPipe else finalPipe
            },
        )

        val firstFailure = assertThrows(IOException::class.java) { lease.close() }
        assertEquals("initial stop response lost", firstFailure.message)
        val secondFailure = assertThrows(IOException::class.java) { lease.close() }
        assertEquals("reconnected stop response lost", secondFailure.message)
        assertEquals("pipe close failed", secondFailure.suppressed.single().message)

        lease.close()
        lease.close()

        assertEquals(2, reconnects)
        assertEquals(listOf(leaseId, leaseId, leaseId), attemptedLeaseIds)
        assertEquals(listOf("initial", "reconnected-1", "reconnected-2"), pipeCloseEvents)
    }
}
