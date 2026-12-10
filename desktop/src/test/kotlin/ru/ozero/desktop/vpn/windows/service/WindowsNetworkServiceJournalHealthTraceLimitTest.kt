package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsNetworkServiceJournalHealthTraceLimitTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `health trace drops a whole entry instead of exceeding its byte limit`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val trace = temp.resolve("health-rpc.trace")
        journal.beginHealthRpcTrace()
        Files.writeString(trace, "x".repeat(64 * 1024))

        journal.recordHealthRpcTrace(UUID.randomUUID(), 42, UUID.randomUUID(), "client-connected")

        assertEquals(64 * 1024L, Files.size(trace))
        assertFalse(Files.readString(trace).contains("client-connected"))
    }

    @Test
    fun `health trace validates process identity and beginning a trace clears prior records`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val trace = temp.resolve("health-rpc.trace")
        val connectionId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val requestId = UUID.fromString("00000000-0000-0000-0000-000000000002")

        journal.beginHealthRpcTrace()
        journal.recordHealthRpcTrace(connectionId, 42, requestId, "client-connected")
        assertTrue(Files.readString(trace).contains("clientPid=42"))
        assertThrows(IllegalArgumentException::class.java) {
            journal.recordHealthRpcTrace(connectionId, 0, requestId, "client-connected")
        }

        journal.beginHealthRpcTrace()

        assertEquals("", Files.readString(trace))
    }
}
