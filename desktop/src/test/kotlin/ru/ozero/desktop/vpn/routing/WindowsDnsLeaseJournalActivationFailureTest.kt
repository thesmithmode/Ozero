package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDnsLeaseJournalActivationFailureTest {
    @Test
    fun `journal record failure prevents any DNS mutation`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val backend = RecordingBackend(initial)
        val journalFailure = IllegalStateException("journal storage unavailable")
        var clearCalls = 0
        val journal = object : WindowsDnsRecoveryJournal {
            override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) {
                assertEquals(17, interfaceIndex)
                assertEquals(initial, snapshot)
                throw journalFailure
            }

            override fun clearAfterRestore(interfaceIndex: Int) {
                clearCalls++
            }

            override fun recover(backend: WindowsDnsBackend) = Unit
        }

        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsDnsLease.install(17, listOf("1.1.1.1"), backend, journal)
        }

        assertSame(journalFailure, failure)
        assertEquals(emptyList<WindowsDnsSnapshot>(), backend.setCalls)
        assertEquals(initial, backend.current)
        assertEquals(0, clearCalls)
    }

    @Test
    fun `readback mismatch rolls DNS back before reporting activation failure`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val desired = WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList())
        val backend = RecordingBackend(initial, reportMismatchAfterApply = true)
        val events = mutableListOf<String>()
        val journal = object : WindowsDnsRecoveryJournal {
            override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) {
                events += "record"
            }

            override fun clearAfterRestore(interfaceIndex: Int) {
                events += "clear"
            }

            override fun recover(backend: WindowsDnsBackend) = Unit
        }

        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsDnsLease.install(18, desired.ipv4, backend, journal)
        }

        assertEquals("Could not safely configure negotiated Windows tunnel DNS", failure.message)
        assertEquals("Windows tunnel DNS settings did not match negotiated FPTN DNS", failure.cause?.message)
        assertEquals(listOf("record", "clear"), events)
        assertEquals(listOf(desired, initial), backend.setCalls)
        assertEquals(initial, backend.current)
    }

    private class RecordingBackend(
        initial: WindowsDnsSnapshot,
        private val reportMismatchAfterApply: Boolean = false,
    ) : WindowsDnsBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        private val initial = initial
        var current = initial
            private set
        private var mismatchReported = false
        val setCalls = mutableListOf<WindowsDnsSnapshot>()

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
            if (reportMismatchAfterApply && !mismatchReported && current != initial) {
                mismatchReported = true
                return WindowsDnsSnapshot(listOf("192.0.2.54"), emptyList())
            }
            return current
        }

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            val requested = WindowsDnsSnapshot(ipv4, ipv6)
            setCalls += requested
            current = requested
        }
    }
}
