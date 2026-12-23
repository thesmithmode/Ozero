package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDnsLeaseInputValidationTest {
    @Test
    fun `DNS installation canonicalizes and deduplicates equivalent servers by family`() {
        val backend = FakeBackend(WindowsDnsSnapshot(listOf("8.8.8.8"), emptyList()))
        val desired = listOf(
            "1.1.1.1",
            "2606:4700:4700:0:0:0:0:1111",
            "2606:4700:4700::1111",
        )

        val lease = WindowsDnsLease.install(17, desired, backend)

        assertEquals(
            listOf(WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111"))),
            backend.setCalls,
        )
        lease.close()
        assertEquals(WindowsDnsSnapshot(listOf("8.8.8.8"), emptyList()), backend.current)
    }

    @Test
    fun `invalid interface and DNS lists are rejected before querying the backend`() {
        val invalidInputs = listOf(
            0 to listOf("1.1.1.1"),
            17 to emptyList(),
            17 to listOf("dns.example"),
            17 to List(RoutePlan.MAX_DNS_SERVERS + 1) { "1.1.1.${it + 1}" },
        )

        invalidInputs.forEach { (interfaceIndex, servers) ->
            val backend = FakeBackend(WindowsDnsSnapshot(listOf("8.8.8.8"), emptyList()))

            assertThrows(IllegalArgumentException::class.java) {
                WindowsDnsLease.install(interfaceIndex, servers, backend)
            }

            assertEquals(0, backend.snapshotCalls)
            assertEquals(emptyList<WindowsDnsSnapshot>(), backend.setCalls)
        }
    }

    @Test
    fun `write ahead DNS journal failure leaves the original settings untouched`() {
        val backend = FakeBackend(WindowsDnsSnapshot(listOf("8.8.8.8"), emptyList()))
        val journalFailure = IllegalStateException("DNS recovery record could not be persisted")
        var journalCalls = 0
        val journal = object : WindowsDnsRecoveryJournal {
            override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) {
                journalCalls++
                assertEquals(17, interfaceIndex)
                assertEquals(backend.current, snapshot)
                throw journalFailure
            }

            override fun clearAfterRestore(interfaceIndex: Int) = Unit
            override fun recover(backend: WindowsDnsBackend) = Unit
        }

        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsDnsLease.install(17, listOf("1.1.1.1"), backend, journal)
        }

        assertEquals(journalFailure, failure)
        assertEquals(1, journalCalls)
        assertEquals(1, backend.snapshotCalls)
        assertEquals(emptyList<WindowsDnsSnapshot>(), backend.setCalls)
        assertEquals(WindowsDnsSnapshot(listOf("8.8.8.8"), emptyList()), backend.current)
    }

    @Test
    fun `snapshot validation respects each independent assignment mode`() {
        val invalid = listOf(
            WindowsDnsSnapshot(emptyList(), emptyList(), ipv4Automatic = false),
            WindowsDnsSnapshot(emptyList(), emptyList(), ipv6Automatic = false),
            WindowsDnsSnapshot(listOf("::1"), emptyList()),
        )
        invalid.forEach { snapshot ->
            assertThrows(IllegalArgumentException::class.java) { snapshot.validate() }
        }
        WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"), true, true).validate()
        WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList(), false, true).validate()
    }

    @Test
    fun `apply rejects changed adapter identity before writing`() {
        val owner = WindowsDnsOwner(17, "00000000-0000-0000-0000-000000000001", "Ozero1")
        val backend = object : WindowsDnsBackend {
            override fun owner(interfaceIndex: Int, expectedName: String) = owner.copy(index = 18)
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("Unexpected DNS read")
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>): Unit =
                error("Unexpected DNS write")
        }
        val record = WindowsDnsRecord(
            owner,
            WindowsDnsSnapshot(emptyList(), emptyList()),
            WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList()),
        )
        val failure = assertThrows(IllegalStateException::class.java) { backend.apply(record) }
        assertEquals("DNS adapter identity changed", failure.message)
    }

    @Test
    fun `activation preserves recognized failures after successful rollback`() {
        val failures = listOf(
            IllegalArgumentException("invalid DNS"),
            RouteConfigurationException("route failure"),
            IllegalStateException("unexpected failure"),
        )
        failures.forEach { failure ->
            val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList())
            val backend = object : WindowsDnsBackend {
                override fun owner(interfaceIndex: Int, expectedName: String) =
                    WindowsDnsOwner(interfaceIndex, "00000000-0000-0000-0000-000000000001", expectedName)

                override fun snapshot(interfaceIndex: Int) = previous
                override fun apply(record: WindowsDnsRecord): Unit = throw failure
            }
            val reported = assertThrows(RuntimeException::class.java) {
                WindowsDnsLease.install(17, listOf("1.1.1.1"), backend, tunnelName = "Ozero1")
            }
            if (failure is IllegalStateException && failure !is RouteConfigurationException) {
                assertEquals(failure, reported.cause)
            } else {
                assertEquals(failure, reported)
            }
        }
    }

    private class FakeBackend(initial: WindowsDnsSnapshot) : WindowsDnsBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        var current = initial
        var snapshotCalls = 0
        val setCalls = mutableListOf<WindowsDnsSnapshot>()

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
            snapshotCalls++
            return current
        }

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            val desired = WindowsDnsSnapshot(ipv4, ipv6)
            setCalls += desired
            current = desired
        }
    }
}
