package ru.ozero.enginefptn

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.TunAttachResult
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FptnTunTransportFailureOrderingTest {
    @Test
    fun `zero length tun read is ignored before the next packet is sent`() = runBlocking {
        val sent = CountDownLatch(1)
        val reads = AtomicInteger()
        val input = object : InputStream() {
            override fun read(): Int = error("fixture uses bulk reads")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = when (reads.getAndIncrement()) {
                0 -> 0
                1 -> {
                    buffer[offset] = 42
                    1
                }
                else -> -1
            }
        }
        val descriptor = mockk<ParcelFileDescriptor>(relaxed = true)
        val ws = mockk<FptnWebSocketClient>(relaxed = true)
        every { ws.nativeCreate(any(), any(), any(), any(), any(), any(), any(), any()) } returns 11L
        every { ws.nativeRun(11L) } returns true
        every { ws.nativeSend(11L, any(), any()) } answers {
            sent.countDown()
            true
        }
        val transport = FptnTunTransport(
            wsClient = ws,
            tunIo = object : FptnTunIo {
                override fun open(tunFd: Int) = FptnTunStreams(descriptor, input, ByteArrayOutputStream())
            },
            stats = MutableStateFlow(EngineStats()),
            onEngineFailed = {},
        )
        try {
            assertIs<TunAttachResult.Success>(
                transport.attach(
                    42, FptnServer("fixture", "example.org", 443, "", null),
                    "192.0.2.1", "fixture", "none", "example.org",
                ),
            )
            assertTrue(sent.await(3, TimeUnit.SECONDS), "packet was not sent")
            withTimeout(3_000) { transport.stop() }
            verify(exactly = 1) { ws.nativeSend(11L, match { it.contentEquals(byteArrayOf(42)) }, 1L) }
        } finally {
            runCatching { withTimeout(3_000) { transport.stop() } }
        }
    }

    @Test
    fun `stop preserves both independent failures and retries both owned resources`() = runBlocking {
        val stopFailure = IOException("native stop failed")
        val closeFailure = IOException("descriptor close failed")
        val fixture = Fixture()
        val stops = AtomicInteger()
        val closes = AtomicInteger()
        every { fixture.ws.nativeStop(11L) } answers {
            if (stops.incrementAndGet() == 1) throw stopFailure
            true
        }
        every { fixture.descriptor.close() } answers {
            if (closes.incrementAndGet() == 1) throw closeFailure
            fixture.releaseRead.countDown()
        }
        try {
            fixture.attach()
            val error = withTimeout(3_000) { assertFailsWith<IOException> { fixture.transport.stop() } }
            // Catch inside withTimeout so coroutine stack-trace recovery cannot copy the exception.
            assertSame(stopFailure, error)
            assertEquals(listOf(closeFailure), error.suppressed.toList())
            assertTrue(fixture.transport.cleanupPending)
            assertTrue(fixture.transport.hasOwnedTransport)
            verify(exactly = 0) { fixture.ws.nativeDestroy(any()) }

            withTimeout(3_000) { fixture.transport.stop() }
            assertFalse(fixture.transport.cleanupPending)
            assertFalse(fixture.transport.hasOwnedTransport)
            assertEquals(2, stops.get())
            assertEquals(2, closes.get())
            verify(exactly = 1) { fixture.ws.nativeDestroy(11L) }
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun `one exception raised twice is not self suppressed and cleanup remains retryable`() = runBlocking {
        val shared = IOException("shared failure")
        val fixture = Fixture()
        val stops = AtomicInteger()
        val closes = AtomicInteger()
        every { fixture.ws.nativeStop(11L) } answers {
            if (stops.incrementAndGet() == 1) throw shared
            true
        }
        every { fixture.descriptor.close() } answers {
            if (closes.incrementAndGet() == 1) throw shared
            fixture.releaseRead.countDown()
        }
        try {
            fixture.attach()
            val error = withTimeout(3_000) { assertFailsWith<IOException> { fixture.transport.stop() } }
            assertSame(shared, error)
            assertTrue(error.suppressed.isEmpty())
            assertTrue(fixture.transport.cleanupPending)
            withTimeout(3_000) { fixture.transport.stop() }
            assertFalse(fixture.transport.hasOwnedTransport)
            verify(exactly = 1) { fixture.ws.nativeDestroy(11L) }
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun `failed native destroy retains its owner after the reader is closed and retries it`() = runBlocking {
        val fixture = Fixture()
        val attempts = AtomicInteger()
        every { fixture.ws.nativeDestroy(11L) } answers {
            if (attempts.incrementAndGet() == 1) throw IOException("destroy failed")
        }
        try {
            fixture.attach()
            val error = withTimeout(3_000) { assertFailsWith<IOException> { fixture.transport.stop() } }
            assertEquals("destroy failed", error.message)
            assertTrue(fixture.transport.cleanupPending)
            assertTrue(fixture.transport.hasOwnedTransport)
            verify(exactly = 1) { fixture.descriptor.close() }
            withTimeout(3_000) { fixture.transport.stop() }
            assertFalse(fixture.transport.cleanupPending)
            assertFalse(fixture.transport.hasOwnedTransport)
            verify(exactly = 1) { fixture.descriptor.close() }
            verify(exactly = 2) { fixture.ws.nativeDestroy(11L) }
        } finally {
            fixture.cleanup()
        }
    }

    private class Fixture {
        private val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val descriptor = mockk<ParcelFileDescriptor>(relaxed = true)
        val ws = mockk<FptnWebSocketClient>(relaxed = true)
        private val input = object : InputStream() {
            override fun read(): Int {
                readStarted.countDown()
                releaseRead.await()
                return -1
            }
        }
        val transport: FptnTunTransport

        init {
            every { descriptor.close() } answers { releaseRead.countDown() }
            every { ws.nativeCreate(any(), any(), any(), any(), any(), any(), any(), any()) } returns 11L
            every { ws.nativeRun(11L) } returns true
            every { ws.nativeStop(11L) } returns true
            transport = FptnTunTransport(
                wsClient = ws,
                tunIo = object : FptnTunIo {
                    override fun open(tunFd: Int) = FptnTunStreams(descriptor, input, ByteArrayOutputStream())
                },
                stats = MutableStateFlow(EngineStats()),
                onEngineFailed = {},
            )
        }

        suspend fun attach() {
            assertIs<TunAttachResult.Success>(
                transport.attach(
                    tunFd = 42,
                    server = FptnServer("fixture", "example.org", 443, "", null),
                    serverIp = "192.0.2.1",
                    token = "fixture",
                    bypassMethod = "none",
                    sniDomain = "example.org",
                ),
            )
            assertTrue(readStarted.await(3, TimeUnit.SECONDS), "TUN reader did not start")
        }

        suspend fun cleanup() {
            releaseRead.countDown()
            runCatching { withTimeout(3_000) { transport.stop() } }
        }
    }
}
