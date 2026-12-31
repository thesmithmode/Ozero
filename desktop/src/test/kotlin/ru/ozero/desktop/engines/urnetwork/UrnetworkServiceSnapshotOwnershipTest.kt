package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkServiceSnapshotOwnershipTest {
    @Test
    fun `a delayed services result does not replace the current account balance after reconnect`() {
        val old = ReportingSession(available = 20)
        val current = ReportingSession(available = 50)
        val sessions = ArrayDeque(listOf(old, current))
        val connection = connection { sessions.removeFirst() }
        assertNull(connection.serviceSnapshot("Europe"))
        connection.connect()
        assertSame(old.balance, connection.serviceSnapshot("Europe")?.balance)

        withPendingSearch(connection, old) { pending ->
            connection.disconnect()
            connection.connect()
            assertSame(current.balance, connection.serviceSnapshot("Japan")?.balance)
            old.release.countDown()
            assertNull(pending.get(5, TimeUnit.SECONDS))
            assertSame(current.balance, connection.serviceSnapshot("US")?.balance)
        }
        assertEquals(listOf("Europe", "France"), old.queries)
        assertEquals(listOf("Japan", "US"), current.queries)
    }

    @Test
    fun `a session retained for cleanup does not publish a late balance`() {
        val session = ReportingSession(available = 20, refuseFirstClose = true)
        val connection = connection { session }
        connection.connect()
        withPendingSearch(connection, session) { pending ->
            assertThrows(IOException::class.java) { connection.disconnect() }
            val failed = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.FAILED, failed.state)
            assertTrue(failed.cleanupPending)
            session.release.countDown()
            assertNull(pending.get(5, TimeUnit.SECONDS))
        }
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        assertNull(connection.serviceSnapshot("France"))
    }

    private fun withPendingSearch(
        connection: UrnetworkDesktopConnection,
        session: ReportingSession,
        scenario: (CompletableFuture<UrnetworkDesktopServices?>) -> Unit,
    ) {
        val pending = CompletableFuture.supplyAsync { connection.serviceSnapshot("France") }
        try {
            assertTrue(session.entered.await(5, TimeUnit.SECONDS))
            scenario(pending)
        } finally {
            session.release.countDown()
            try {
                pending.get(5, TimeUnit.SECONDS)
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun connection(start: () -> UrnetworkDesktopRuntimeSession) =
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(Path.of("."), "test"), startSession = start)

    private class ReportingSession(
        available: Long,
        refuseFirstClose: Boolean = false,
    ) : UrnetworkDesktopRuntimeSession {
        val balance = UrnetworkDesktopBalance(available, 1, 0, 1, false)
        val queries = CopyOnWriteArrayList<String>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val refuseClose = AtomicBoolean(refuseFirstClose)
        private val exit = CompletableFuture<Throwable>()

        override fun isReady() = true
        override fun exitSignal() = exit
        override fun close() {
            if (refuseClose.compareAndSet(true, false)) throw IOException("session cleanup is pending")
        }

        override fun serviceSnapshot(query: String): UrnetworkDesktopServices {
            queries += query
            // The previous account has already produced this value; only its delivery is held.
            val snapshot = UrnetworkDesktopServices(null, balance = balance, balanceLoad = UrnetworkServiceLoad.READY)
            if (query == "France") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            return snapshot
        }
    }
}
