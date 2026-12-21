package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDnsLeaseJournalRetryTest {
    @Test
    fun `journal clear failure retries exact DNS restoration before completing close`() {
        val events = mutableListOf<String>()
        val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val desired = WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList())
        val backend = StatefulDnsBackend(previous, events)
        var clearAttempts = 0
        val journal = object : WindowsDnsRecoveryJournal {
            override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) {
                assertEquals(previous, snapshot)
                events += "journal-record"
            }

            override fun clearAfterRestore(interfaceIndex: Int) {
                clearAttempts++
                events += "journal-clear-$clearAttempts"
                if (clearAttempts == 1) error("journal confirmation is temporarily unavailable")
            }

            override fun recover(backend: WindowsDnsBackend) = Unit
        }
        val lease = WindowsDnsLease.install(17, desired.ipv4, backend, journal)

        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertEquals(previous, backend.current)
        assertEquals(listOf("journal-record", "set-desired", "set-previous", "journal-clear-1"), events)

        lease.close()
        lease.close()

        assertEquals(
            listOf(
                "journal-record", "set-desired", "set-previous", "journal-clear-1",
                "journal-clear-2",
            ),
            events,
        )
        assertEquals(2, clearAttempts)
        assertEquals(previous, backend.current)
    }

    @Test
    fun `mismatched restored DNS snapshot retains journal until exact settings are observed`() {
        val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val desired = WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList())
        val backend = StatefulDnsBackend(previous, mutableListOf(), mismatchFirstRestore = true)
        var clearAttempts = 0
        val journal = object : WindowsDnsRecoveryJournal {
            override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) = Unit

            override fun clearAfterRestore(interfaceIndex: Int) {
                clearAttempts++
            }

            override fun recover(backend: WindowsDnsBackend) = Unit
        }
        val lease = WindowsDnsLease.install(18, desired.ipv4, backend, journal)

        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertEquals(0, clearAttempts)
        assertEquals(WindowsDnsSnapshot(listOf("192.0.2.54"), emptyList()), backend.current)

        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertEquals(0, clearAttempts)
        assertEquals(2, backend.setCalls.size)
        backend.current = desired
        lease.close()

        assertEquals(1, clearAttempts)
        assertEquals(previous, backend.current)
        assertEquals(3, backend.setCalls.size)
    }

    private class StatefulDnsBackend(
        initial: WindowsDnsSnapshot,
        private val events: MutableList<String>,
        mismatchFirstRestore: Boolean = false,
    ) : WindowsDnsBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        private val initial = initial
        private var mismatchFirstRestore = mismatchFirstRestore
        var current = initial
        val setCalls = mutableListOf<WindowsDnsSnapshot>()

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = current

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            val requested = WindowsDnsSnapshot(ipv4, ipv6)
            setCalls += requested
            when {
                requested == initial && mismatchFirstRestore -> {
                    mismatchFirstRestore = false
                    current = WindowsDnsSnapshot(listOf("192.0.2.54"), emptyList())
                    events += "set-mismatched-restore"
                }
                requested == initial -> {
                    current = requested
                    events += "set-previous"
                }
                else -> {
                    current = requested
                    events += "set-desired"
                }
            }
        }
    }
}
