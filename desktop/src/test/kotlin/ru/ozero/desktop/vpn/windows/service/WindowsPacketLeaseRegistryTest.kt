package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsPacketLeaseRegistryTest {
    private val owner = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
    private val other = owner.copy(processId = 124)
    private val id = UUID.randomUUID()

    @Test
    fun `only exact authenticated owner and lease can use or stop a packet tunnel`() {
        var closed = 0
        var started = 0
        val registry = WindowsPacketLeaseRegistry { caller, leaseId, kind ->
            assertEquals(owner, caller)
            assertEquals(id, leaseId)
            assertEquals(WindowsPacketTunnelKind.URNETWORK, kind)
            started++
            AutoCloseable { closed++ }
        }
        assertThrows(IllegalArgumentException::class.java) {
            registry.start(owner.copy(local = false), id, WindowsPacketTunnelKind.URNETWORK)
        }
        registry.start(owner, id, WindowsPacketTunnelKind.URNETWORK)
        assertEquals(1, started)
        registry.requireOwner(owner, id)
        assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(other, id) }
        assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(owner, UUID.randomUUID()) }
        assertThrows(IllegalArgumentException::class.java) { registry.stop(other, id) }
        assertThrows(IllegalStateException::class.java) {
            registry.start(other, UUID.randomUUID(), WindowsPacketTunnelKind.FPTN)
        }
        registry.disconnect(other)
        assertEquals(0, closed)
        registry.stop(owner, id)
        registry.stop(owner, id)
        assertEquals(1, closed)
    }

    @Test
    fun `failed disconnect cleanup remains owned and blocks reuse until retry`() {
        var calls = 0
        val registry = WindowsPacketLeaseRegistry { _, _, _ ->
            AutoCloseable {
                calls++
                if (calls == 1) error("retry")
            }
        }
        registry.start(owner, id, WindowsPacketTunnelKind.FPTN)
        assertThrows(IllegalStateException::class.java) { registry.disconnect(owner) }
        assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(owner, id) }
        assertThrows(IllegalStateException::class.java) {
            registry.start(other, UUID.randomUUID(), WindowsPacketTunnelKind.URNETWORK)
        }
        registry.retryDisconnected()
        assertEquals(2, calls)
        registry.start(other, UUID.randomUUID(), WindowsPacketTunnelKind.URNETWORK)
        registry.shutdown()
        assertEquals(3, calls)
    }

    @Test
    fun `failed startup retains cleanup for the authenticated owner`() {
        var closed = 0
        val registry = WindowsPacketLeaseRegistry { _, _, _ ->
            throw WindowsPacketStartFailure(AutoCloseable { closed++ }, IllegalStateException("start"))
        }
        assertThrows(WindowsPacketStartFailure::class.java) {
            registry.start(owner, id, WindowsPacketTunnelKind.FPTN)
        }
        assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(owner, id) }
        assertThrows(IllegalStateException::class.java) {
            registry.start(other, UUID.randomUUID(), WindowsPacketTunnelKind.FPTN)
        }
        registry.disconnect(owner)
        assertEquals(1, closed)
    }

    @Test
    fun `failed stop never republishes a partially closed tunnel`() {
        var calls = 0
        val registry = WindowsPacketLeaseRegistry { _, _, _ ->
            AutoCloseable {
                calls++
                if (calls == 1) error("retry")
            }
        }
        registry.start(owner, id, WindowsPacketTunnelKind.FPTN)
        assertThrows(IllegalStateException::class.java) { registry.stop(owner, id) }
        assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(owner, id) }
        assertThrows(IllegalStateException::class.java) {
            registry.start(other, UUID.randomUUID(), WindowsPacketTunnelKind.URNETWORK)
        }
        registry.stop(owner, id)
        registry.start(other, UUID.randomUUID(), WindowsPacketTunnelKind.URNETWORK)
        registry.shutdown()
        assertEquals(3, calls)
    }

    @Test
    fun `an old stop request cannot retire the next lease even for the same process`() {
        val closed = mutableListOf<UUID>()
        val registry = WindowsPacketLeaseRegistry { _, leaseId, _ -> AutoCloseable { closed += leaseId } }
        val next = UUID.randomUUID()
        registry.start(owner, id, WindowsPacketTunnelKind.FPTN)
        registry.stop(owner, id)
        registry.start(owner, next, WindowsPacketTunnelKind.URNETWORK)
        assertThrows(IllegalArgumentException::class.java) { registry.stop(owner, id) }
        assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(owner, id) }
        registry.requireOwner(owner, next)
        assertEquals(listOf(id), closed)
        registry.stop(owner, next)
        assertEquals(listOf(id, next), closed)
    }

    @Test
    fun `different session or SID cannot attach to a packet lease with the same PID`() {
        val registry = WindowsPacketLeaseRegistry { _, _, _ -> AutoCloseable {} }
        registry.start(owner, id, WindowsPacketTunnelKind.FPTN)
        for (impostor in listOf(owner.copy(sessionId = 2), owner.copy(userSid = "S-1-5-21-101"))) {
            assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(impostor, id) }
            assertThrows(IllegalArgumentException::class.java) { registry.stop(impostor, id) }
        }
        registry.requireOwner(owner, id)
        registry.stop(owner, id)
    }

    @Test
    fun `cleanup does not hold the registry lock while listener checks ownership`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val registry = WindowsPacketLeaseRegistry { _, _, _ ->
            AutoCloseable {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        registry.start(owner, id, WindowsPacketTunnelKind.FPTN)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val stop = executor.submit { registry.stop(owner, id) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(owner, id) }
            release.countDown()
            stop.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `disconnect during startup is recorded without waiting for backend and cleans the result`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var closed = 0
        val registry = WindowsPacketLeaseRegistry { _, _, _ ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            AutoCloseable { closed++ }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val start = executor.submit { registry.start(owner, id, WindowsPacketTunnelKind.FPTN) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            registry.disconnect(owner)
            release.countDown()
            assertThrows(ExecutionException::class.java) { start.get(5, TimeUnit.SECONDS) }
            assertEquals(1, closed)
            assertThrows(IllegalStateException::class.java) { registry.requireOwner(owner, id) }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `disconnected failed startup keeps incomplete cleanup until retry`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var cleanupCalls = 0
        val registry = WindowsPacketLeaseRegistry { _, _, _ ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw WindowsPacketStartFailure(
                AutoCloseable {
                    cleanupCalls++
                    if (cleanupCalls == 1) error("cleanup pending")
                },
                IllegalStateException("startup failed"),
            )
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val start = executor.submit { registry.start(owner, id, WindowsPacketTunnelKind.FPTN) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            registry.markDisconnected(owner)
            release.countDown()
            val failure = assertThrows(ExecutionException::class.java) { start.get(5, TimeUnit.SECONDS) }
            assertTrue(failure.cause is WindowsPacketStartFailure)
            assertThrows(IllegalArgumentException::class.java) { registry.requireOwner(owner, id) }
            assertThrows(IllegalStateException::class.java) { registry.retryDisconnected() }
            assertThrows(IllegalStateException::class.java) { registry.requireNoActivePacketTunnel() }
            registry.retryDisconnected()
            registry.requireNoActivePacketTunnel()
            assertEquals(2, cleanupCalls)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
