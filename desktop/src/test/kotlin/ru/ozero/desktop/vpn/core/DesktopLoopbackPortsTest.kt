package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CancellationException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DesktopLoopbackPortsTest {
    @Test
    fun `parallel starts skip reserved ports without blocking each other`() {
        val entered = CyclicBarrier(2)
        val release = CyclicBarrier(2)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit<Int> {
                DesktopLoopbackPorts.withFreshPort(allocate = { 41_001 }) { port ->
                    entered.await(5, TimeUnit.SECONDS)
                    release.await(5, TimeUnit.SECONDS)
                    port
                }
            }
            entered.await(5, TimeUnit.SECONDS)
            val candidates = ArrayDeque(listOf(41_001, 41_002))
            val second = DesktopLoopbackPorts.withFreshPort(allocate = candidates::removeFirst) { port ->
                release.await(5, TimeUnit.SECONDS)
                port
            }
            assertEquals(41_002, second)
            assertEquals(41_001, first.get(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `failed or cancelled start releases its reservation`() {
        for (failure in listOf(IllegalStateException("failed"), CancellationException("cancelled"))) {
            val thrown = assertThrows(failure.javaClass) {
                DesktopLoopbackPorts.withFreshPort(allocate = { 41_003 }, isTaken = { false }) { throw failure }
            }
            assertSame(failure, thrown)
            assertEquals(41_003, DesktopLoopbackPorts.withFreshPort(allocate = { 41_003 }) { it })
        }
        assertThrows(AssertionError::class.java) {
            DesktopLoopbackPorts.withFreshPort(allocate = { 41_003 }) { throw AssertionError("failed") }
        }
        assertEquals(41_003, DesktopLoopbackPorts.withFreshPort(allocate = { 41_003 }) { it })
    }

    @Test
    fun `reservation collisions exhaust the budget and respect interruption`() {
        DesktopLoopbackPorts.withFreshPort(allocate = { 41_004 }) {
            var allocations = 0
            var starts = 0
            assertThrows(IllegalStateException::class.java) {
                DesktopLoopbackPorts.withFreshPort(attempts = 2, allocate = {
                    allocations++
                    41_004
                }) {
                    starts++
                }
            }
            assertEquals(2, allocations)
            assertEquals(0, starts)
            allocations = 0
            try {
                assertThrows(InterruptedException::class.java) {
                    DesktopLoopbackPorts.withFreshPort(allocate = {
                        allocations++
                        Thread.currentThread().interrupt()
                        41_004
                    }) { error("reserved port was started") }
                }
                assertEquals(1, allocations)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `allocated port is free on loopback and detected once another process binds it`() {
        val port = DesktopLoopbackPorts.allocate()
        assertTrue(port in 1..65_535)
        assertFalse(DesktopLoopbackPorts.isTaken(port))
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use {
            assertTrue(DesktopLoopbackPorts.isTaken(port))
        }
    }

    @Test
    fun `a UDP only listener counts as a port collision and remains owned by the original process`() {
        val address = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, address).use { listener ->
            val port = listener.localPort
            assertTrue(DesktopLoopbackPorts.isTaken(port))
            val alternatives = ArrayDeque(listOf(port, DesktopLoopbackPorts.allocate()))
            DesktopLoopbackPorts.withFreshPort(allocate = alternatives::removeFirst) {
                DatagramSocket(it, address)
            }.use { replacement -> assertTrue(replacement.localPort != port) }
            assertTrue(alternatives.isEmpty())
            assertFalse(listener.isClosed)
        }
    }

    @Test
    fun `interruption prevents the first allocation and child launch even if allocation sets the flag`() {
        for (beforeAllocation in listOf(true, false)) {
            var allocations = 0
            try {
                if (beforeAllocation) Thread.currentThread().interrupt()
                assertThrows(InterruptedException::class.java) {
                    DesktopLoopbackPorts.withFreshPort(allocate = {
                        allocations++
                        Thread.currentThread().interrupt()
                        41_005
                    }) { error("interrupted launch must not run") }
                }
                assertTrue(Thread.currentThread().isInterrupted)
                assertEquals(if (beforeAllocation) 0 else 1, allocations)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `a child that lost its port to another listener is restarted on a fresh port`() {
        val thief = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thief.use {
            val ports = ArrayDeque(listOf(thief.localPort, DesktopLoopbackPorts.allocate()))
            val tried = mutableListOf<Int>()
            val bound = DesktopLoopbackPorts.withFreshPort(allocate = ports::removeFirst) { port ->
                tried += port
                ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
            }
            bound.use { listener ->
                assertEquals(2, tried.size)
                assertEquals(tried.last(), listener.localPort)
                Socket().use { client -> client.connect(InetSocketAddress("127.0.0.1", listener.localPort), 1_000) }
            }
        }
    }

    @Test
    fun `failures unrelated to the port are reported immediately`() {
        var starts = 0
        val failure = IllegalStateException("bad config")
        val thrown = assertThrows(IllegalStateException::class.java) {
            DesktopLoopbackPorts.withFreshPort(allocate = { 40_000 }, isTaken = { false }) {
                starts++
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(1, starts)
    }

    @Test
    fun `cancellation is propagated without checking the port or retrying`() {
        var starts = 0
        var checks = 0
        val cancellation = CancellationException("cancelled")
        val thrown = assertThrows(CancellationException::class.java) {
            DesktopLoopbackPorts.withFreshPort(allocate = { 40_000 }, isTaken = {
                checks++
                true
            }) {
                starts++
                throw cancellation
            }
        }
        assertSame(cancellation, thrown)
        assertEquals(1, starts)
        assertEquals(0, checks)
    }

    @Test
    fun `interruption before or during port check prevents retry and preserves the flag`() {
        for (interruptDuringCheck in listOf(false, true)) {
            var starts = 0
            var checks = 0
            val failure = IllegalStateException("startup failed")
            try {
                val thrown = assertThrows(IllegalStateException::class.java) {
                    DesktopLoopbackPorts.withFreshPort(
                        allocate = { 40_000 },
                        isTaken = {
                            checks++
                            if (interruptDuringCheck) Thread.currentThread().interrupt()
                            true
                        },
                    ) {
                        starts++
                        if (!interruptDuringCheck) Thread.currentThread().interrupt()
                        throw failure
                    }
                }
                assertSame(failure, thrown)
                assertEquals(1, starts)
                assertEquals(if (interruptDuringCheck) 1 else 0, checks)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `port races stop after the attempt budget and interruption is never retried`() {
        var starts = 0
        assertThrows(IllegalStateException::class.java) {
            DesktopLoopbackPorts.withFreshPort(attempts = 3, allocate = { 40_001 }, isTaken = { true }) {
                starts++
                error("taken")
            }
        }
        assertEquals(3, starts)
        starts = 0
        assertThrows(InterruptedException::class.java) {
            DesktopLoopbackPorts.withFreshPort(allocate = { 40_002 }, isTaken = { true }) {
                starts++
                throw InterruptedException()
            }
        }
        assertEquals(1, starts)
        assertThrows(IllegalArgumentException::class.java) {
            DesktopLoopbackPorts.withFreshPort(attempts = 0) { it }
        }
    }
}
