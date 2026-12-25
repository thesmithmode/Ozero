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
import kotlin.test.assertTrue

class FptnTunTransportCloseRecoveryTest {
    @Test
    fun `failed descriptor close retains blocked reader and native owner until retry`() = runBlocking {
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                readStarted.countDown()
                releaseRead.await()
                return -1
            }
        }
        val attempts = AtomicInteger()
        val descriptor = mockk<ParcelFileDescriptor>(relaxed = true)
        every { descriptor.close() } answers {
            if (attempts.incrementAndGet() == 1) throw IOException("fixture close failure")
            releaseRead.countDown()
        }
        val ws = mockk<FptnWebSocketClient>(relaxed = true)
        every { ws.nativeCreate(any(), any(), any(), any(), any(), any(), any(), any()) } returns 11L
        every { ws.nativeRun(11L) } returns true
        every { ws.nativeStop(11L) } returns true
        val transport = FptnTunTransport(
            wsClient = ws,
            tunIo = object : FptnTunIo {
                override fun open(tunFd: Int) = FptnTunStreams(descriptor, input, ByteArrayOutputStream())
            },
            stats = MutableStateFlow(EngineStats()),
            onEngineFailed = {},
        )
        try {
            val result = transport.attach(
                tunFd = 42,
                server = FptnServer("fixture", "example.org", 443, "", null),
                serverIp = "192.0.2.1",
                token = "fixture",
                bypassMethod = "none",
                sniDomain = "example.org",
            )
            assertIs<TunAttachResult.Success>(result)
            assertTrue(readStarted.await(3, TimeUnit.SECONDS), "TUN reader did not enter the blocking read")

            val failure = assertFailsWith<IOException> { withTimeout(3_000) { transport.stop() } }
            assertEquals("fixture close failure", failure.message)
            assertTrue(transport.cleanupPending)
            assertTrue(transport.hasOwnedTransport)
            verify(exactly = 0) { ws.nativeDestroy(any()) }

            withTimeout(3_000) { transport.stop() }
            assertFalse(transport.cleanupPending)
            assertFalse(transport.hasOwnedTransport)
            assertEquals(2, attempts.get())
            verify(exactly = 1) { ws.nativeDestroy(11L) }
        } finally {
            releaseRead.countDown()
            runCatching { withTimeout(3_000) { transport.stop() } }
        }
    }
}
