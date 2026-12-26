package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

class WindowsDirectFlowRegistryTest {
    @Test
    fun `cleanup attempts every flow and retains all failures`() {
        val first = IOException("first cleanup")
        val second = IOException("second cleanup")
        val calls = mutableListOf<Int>()
        val failure = assertThrows(IOException::class.java) {
            closeWindowsDirectFlows(
                listOf(
                    {
                        calls += 1
                        throw first
                    },
                    { calls += 2 },
                    {
                        calls += 3
                        throw second
                    },
                ),
            )
        }
        assertSame(first, failure)
        assertEquals(listOf(second), failure.suppressed.toList())
        assertEquals(listOf(1, 2, 3), calls)
    }

    @Test
    fun `unverified caller never creates a data pipe or physical socket`() {
        val registry = WindowsDirectFlowRegistry(openPipe = { _, _ -> error("pipe must not open") })
        val caller = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
        assertThrows(IllegalArgumentException::class.java) {
            registry.start(caller, UUID.randomUUID(), UUID.randomUUID(), "8.8.8.8", 443, WindowsDirectTransport.TCP) {
                false
            }
        }
    }

    @Test
    @Timeout(15)
    fun `explicit stop waits for concurrent automatic retirement`() {
        val caller = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
        val route = UUID.randomUUID()
        val flow = UUID.randomUUID()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val registry = WindowsDirectFlowRegistry(openPipe = { owner, id ->
            object : WindowsPacketPipeSession by FakePipe(owner, id) {
                override fun accept(cancelled: () -> Boolean) = false
                override fun close() {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
        })
        val executor = Executors.newSingleThreadExecutor()
        try {
            registry.start(caller, route, flow, "8.8.8.8", 443, WindowsDirectTransport.TCP) { true }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stop = executor.submit { registry.stop(caller, route, flow) }
            release.countDown()
            stop.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    @Timeout(20)
    fun `route stop revokes every flow even when one permit needs retry`() {
        val caller = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
        val route = UUID.randomUUID()
        val installed = CountDownLatch(2)
        val removed = AtomicInteger()
        val attempts = AtomicInteger()
        val allowRetry = AtomicBoolean(false)
        val registry = WindowsDirectFlowRegistry(
            openPipe = { owner, id -> FakePipe(owner, id) },
            openSocket = { _, _, _ -> FakeSocket() },
            permit = {
                val first = attempts.getAndIncrement() == 0
                object : WindowsDirectPermit {
                    override fun install(socket: WindowsDirectBoundSocket) {
                        installed.countDown()
                    }
                    override fun close() {
                        if (first && !allowRetry.get()) {
                            throw IOException("permit cleanup pending")
                        }
                        removed.incrementAndGet()
                    }
                }
            },
        )
        repeat(2) {
            registry.start(caller, route, UUID.randomUUID(), "8.8.8.8", 443, WindowsDirectTransport.TCP) { true }
        }
        assertTrue(installed.await(5, TimeUnit.SECONDS))
        assertThrows(IOException::class.java) { registry.stopRoute(route) }
        assertEquals(1, removed.get())
        allowRetry.set(true)
        registry.stopRoute(route)
        assertEquals(2, removed.get())
    }

    private class FakePipe(private val owner: WindowsPipeCaller, private val id: UUID) : WindowsPacketPipeSession {
        private val input = PipedInputStream()
        private val sender = PipedOutputStream(input)
        override val channel = object : WindowsPacketChannel {
            override val input = DataInputStream(this@FakePipe.input)
            override val output = DataOutputStream(ByteArrayOutputStream())
            override fun close() = abort()
        }
        override fun accept(cancelled: () -> Boolean) = !cancelled()
        override fun readLeaseId(cancelled: () -> Boolean) = if (cancelled()) null else id
        override fun authenticate() = owner
        override fun abort() {
            sender.close()
            input.close()
        }
        override fun close() = abort()
    }

    private class FakeSocket : WindowsDirectDuplexSocket {
        override val flow = WindowsEgressGuard.DirectFlow(3, "192.168.1.10", 50000, "8.8.8.8", 443, 6)
        private val stopped = CountDownLatch(1)
        override fun connect() = Unit
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            stopped.await()
            return -1
        }
        override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
        override fun receiveDatagram(buffer: ByteArray) = error("not UDP")
        override fun sendDatagram(buffer: ByteArray, length: Int) = error("not UDP")
        override fun shutdownWrite() = Unit
        override fun shutdown() {
            stopped.countDown()
        }
        override fun close() = Unit
    }
}
