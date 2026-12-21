package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDnsLeaseTest {
    @Test
    fun `install applies negotiated servers and close restores both address families`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8:0:0:0:0:0:53"))
        val desired = WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111"))
        val backend = FakeWindowsDnsBackend(initial)

        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1", "2606:4700:4700::1111"), backend)

        assertEquals(desired, backend.current)
        lease.close()
        assertEquals(initial, backend.current)
        assertEquals(listOf(desired, initial), backend.setCalls)
    }

    @Test
    fun `snapshot failure does not mutate tunnel DNS`() {
        val backend = FakeWindowsDnsBackend(WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList())).apply {
            failSnapshotCall = 1
        }

        assertThrows(IllegalStateException::class.java) {
            WindowsDnsLease.install(17, listOf("1.1.1.1"), backend)
        }

        assertEquals(emptyList<WindowsDnsSnapshot>(), backend.setCalls)
        assertEquals(WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList()), backend.current)
    }

    @Test
    fun `failed partial apply restores the original DNS snapshot`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val backend = FakeWindowsDnsBackend(initial).apply { failAfterNextSet = true }

        assertThrows(RouteConfigurationException::class.java) {
            WindowsDnsLease.install(17, listOf("1.1.1.1", "2606:4700:4700::1111"), backend)
        }

        assertEquals(initial, backend.current)
    }

    @Test
    fun `failed install retains rollback lease when rollback set fails`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val backend = FakeWindowsDnsBackend(initial).apply {
            failAfterNextSet = true
            failRestore = true
        }

        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsDnsLease.install(17, listOf("1.1.1.1", "2606:4700:4700::1111"), backend)
        }

        assertEquals(1, failure.cause?.suppressed?.size)
        assertEquals(WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111")), backend.current)
        val pendingCleanup = requireNotNull(failure.pendingCleanup)
        backend.failRestore = false
        pendingCleanup.close()

        assertEquals(initial, backend.current)
    }

    @Test
    fun `DNS restoration remains retryable after transient failure`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList())
        val backend = FakeWindowsDnsBackend(initial)
        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1"), backend)
        backend.failRestore = true

        assertThrows(IllegalStateException::class.java) { lease.close() }
        backend.failRestore = false
        lease.close()

        assertEquals(initial, backend.current)
    }

    @Test
    fun `repeated close restores DNS only once`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val backend = FakeWindowsDnsBackend(initial)
        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1", "2606:4700:4700::1111"), backend)

        lease.close()
        lease.close()

        assertEquals(
            listOf(
                WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111")),
                initial,
            ),
            backend.setCalls
        )
        assertEquals(initial, backend.current)
    }

    @Test
    fun `restore snapshot failure keeps close retryable`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val backend = FakeWindowsDnsBackend(initial)
        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1", "2606:4700:4700::1111"), backend)
        backend.failSnapshotCall = 3

        assertThrows(IllegalStateException::class.java) { lease.close() }
        backend.failSnapshotCall = null
        lease.close()

        assertEquals(initial, backend.current)
        assertEquals(2, backend.setCalls.size)
    }

    @Test
    fun `close preserves DNS changed by a successor`() {
        val backend = FakeWindowsDnsBackend(WindowsDnsSnapshot(emptyList(), emptyList()))
        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1"), backend)
        val successor = WindowsDnsSnapshot(listOf("9.9.9.9"), emptyList())
        backend.current = successor
        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertEquals(successor, backend.current)
    }

    @Test
    fun `close refuses a reused interface index`() {
        val backend = FakeWindowsDnsBackend(WindowsDnsSnapshot(emptyList(), emptyList()))
        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1"), backend)
        backend.changedOwner = true
        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertEquals(WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList()), backend.current)
    }

    @Test
    fun `close releases a disappeared tunnel without writing to reused index`() {
        val backend = FakeWindowsDnsBackend(WindowsDnsSnapshot(emptyList(), emptyList()))
        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1"), backend)
        backend.gone = true
        lease.close()
        assertEquals(1, backend.setCalls.size)
    }

    private class FakeWindowsDnsBackend(initial: WindowsDnsSnapshot) : WindowsDnsBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                if (changedOwner) "replacement" else "original",
                expectedName,
            )
        var changedOwner = false
        var gone = false
        override fun isGone(owner: WindowsDnsOwner) = gone

        private val initial = initial
        var current = initial
        var failAfterNextSet = false
        var failRestore = false
        var failSnapshotCall: Int? = null
        val setCalls = mutableListOf<WindowsDnsSnapshot>()
        private var snapshotCalls = 0

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
            snapshotCalls++
            if (snapshotCalls == failSnapshotCall) throw IllegalStateException("simulated DNS snapshot failure")
            return current
        }

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            val requested = WindowsDnsSnapshot(ipv4, ipv6)
            setCalls += requested
            if (failRestore && requested == initial) {
                throw IllegalStateException("transient DNS restore failure")
            }
            current = requested
            if (failAfterNextSet) {
                failAfterNextSet = false
                throw IllegalStateException("simulated partial Windows DNS apply")
            }
        }
    }
}
