package ru.ozero.desktop.vpn.windows.service

import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkServiceJournalLeaseLifecycleTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `network lease journal advances pending to active across instances and clears only its owner`() {
        val leaseId = UUID.randomUUID()
        val otherLeaseId = UUID.randomUUID()
        val ownerSid = "S-1-5-21-1-2-3-1001"
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1"),
            bypassRoutes = listOf("198.51.100.8/32"),
            dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111"),
        )
        val journalFile = temp.resolve("network-lease.bin")
        WindowsNetworkServiceJournal(temp).persistPending(leaseId, ownerSid, plan)
        val pendingBytes = Files.readAllBytes(journalFile)

        assertEquals(PENDING_STATE, readLease(journalFile).state)
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkServiceJournal(temp).markActive(otherLeaseId)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkServiceJournal(temp).persistPending(otherLeaseId, ownerSid, plan)
        }
        assertTrue(pendingBytes.contentEquals(Files.readAllBytes(journalFile)))

        WindowsNetworkServiceJournal(temp).markActive(leaseId)
        val activeBytes = Files.readAllBytes(journalFile)
        val activeRecord = readLease(journalFile)
        assertFalse(pendingBytes.contentEquals(activeBytes))
        assertEquals(ACTIVE_STATE, activeRecord.state)
        assertEquals(ownerSid, activeRecord.ownerSid)
        assertEquals(leaseId, activeRecord.request.leaseId)
        assertEquals(plan, activeRecord.request.plan)

        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkServiceJournal(temp).clear(otherLeaseId)
        }
        assertTrue(activeBytes.contentEquals(Files.readAllBytes(journalFile)))

        WindowsNetworkServiceJournal(temp).clear(leaseId)
        WindowsNetworkServiceJournal(temp).clear(leaseId)

        assertFalse(Files.exists(journalFile))
    }

    private fun readLease(path: Path): LeaseRecord = DataInputStream(Files.newInputStream(path)).use { input ->
        assertEquals(LEASE_MAGIC, input.readInt())
        val state = input.readUnsignedByte()
        val ownerSid = input.readUTF()
        val payload = ByteArray(input.readInt()).also { input.readFully(it) }
        assertEquals(0, input.available())
        val request = WindowsNetworkBrokerProtocol.decodeRequest(payload)
        assertTrue(request is WindowsNetworkBrokerProtocol.Request.Start)
        LeaseRecord(state, ownerSid, request as WindowsNetworkBrokerProtocol.Request.Start)
    }

    private data class LeaseRecord(
        val state: Int,
        val ownerSid: String,
        val request: WindowsNetworkBrokerProtocol.Request.Start,
    )

    private companion object {
        const val LEASE_MAGIC = 0x4f5a4c31
        const val PENDING_STATE = 1
        const val ACTIVE_STATE = 2
    }
}
