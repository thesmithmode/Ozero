package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsAutoGuardTest {
    private val first = UUID.randomUUID()
    private val second = UUID.randomUUID()
    private val events = mutableListOf<String>()
    private var failTransfer = false
    private var failStop = false
    private val broker = object : WindowsAutoGuardBroker {
        override fun transfer(id: UUID) {
            events += "transfer:$id"
            if (failTransfer) throw IOException("response lost")
        }
        override fun stopHev(id: UUID) {
            events += "stop-hev:$id"
            if (failStop) throw IOException("stop failed")
        }
        override fun stopGuard(id: UUID) {
            events += "stop-guard:$id"
            if (failStop) throw IOException("stop failed")
        }
    }

    @Test
    fun `lost broker guard prevents preflight of a new Auto attempt`() {
        val guard = WindowsAutoGuard(broker)
        guard.beginStart(first)
        guard.started(first)
        guard.transfer()
        failTransfer = true
        assertThrows(IOException::class.java) { guard.requireBrokerGuard() }
        assertEquals(listOf("transfer:$first", "transfer:$first"), events)
    }

    @Test
    fun `successful transfer retains identity and passes it only to successor`() {
        val guard = WindowsAutoGuard(broker)
        assertEquals(null, guard.beginStart(first))
        guard.started(first)
        guard.transfer()
        assertEquals(first, guard.beginStart(second))
        guard.started(second)
        guard.prepareStop()
        guard.closeHev(second)
        guard.close()
        assertEquals(listOf("transfer:$first", "stop-hev:$second"), events)
    }

    @Test
    fun `failed transfer retains owner and explicit stop remains retryable`() {
        val guard = WindowsAutoGuard(broker)
        guard.beginStart(first)
        guard.started(first)
        failTransfer = true
        assertThrows(IOException::class.java) { guard.transfer() }
        assertThrows(IllegalStateException::class.java) { guard.beginStart(second) }
        failStop = true
        assertThrows(IOException::class.java) { guard.close() }
        failStop = false
        guard.close()
        assertEquals(listOf("transfer:$first", "stop-hev:$first", "stop-hev:$first", "stop-guard:$first"), events)
    }

    @Test
    fun `lost successor start response retains both identities until explicit cleanup`() {
        val guard = WindowsAutoGuard(broker)
        guard.beginStart(first)
        guard.started(first)
        guard.transfer()
        guard.beginStart(second)
        guard.requestIssued(second)
        guard.startFailed(second)
        assertThrows(IllegalStateException::class.java) { guard.beginStart(UUID.randomUUID()) }
        guard.close()
        assertEquals(listOf("transfer:$first", "stop-hev:$second", "stop-guard:$first"), events)
    }

    @Test
    fun `failure before start is sent retains the previous guard without an unknown lease`() {
        val guard = WindowsAutoGuard(broker)
        guard.beginStart(first)
        guard.started(first)
        guard.transfer()
        guard.beginStart(second)
        guard.startFailed(second)
        guard.close()
        assertEquals(listOf("transfer:$first", "stop-guard:$first"), events)
    }

    @Test
    fun `failed successor cleanup transfers its HEV back to a guard`() {
        val guard = WindowsAutoGuard(broker)
        guard.beginStart(first)
        guard.started(first)
        guard.transfer()
        guard.beginStart(second)
        guard.started(second)
        guard.closeHev(second)
        assertTrue(guard.guarded)
        assertEquals(second, guard.beginStart(UUID.randomUUID()))
        assertFalse(events.any { it.startsWith("stop-") })
    }
}
