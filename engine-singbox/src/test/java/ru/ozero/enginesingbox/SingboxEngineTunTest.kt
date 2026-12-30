package ru.ozero.enginesingbox

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.TunAttachResult
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxEngineTunTest {

    @Test
    fun `stop clears runtime state when remote stop times out`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.stopAndWait(any(), 3_000L) } returns false
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("pendingConfig", "{}")
        engine.setPrivateField("pendingSocksPort", 49408)
        engine.setPrivateField("activeSocksPort", 49409)
        engine.setPrivateField("chainMode", true)
        engine.setPrivateField("activeTunAutoSelect", true)

        engine.stop()

        assertEquals(0, engine.privateIntField("pendingSocksPort"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
        assertEquals(null, engine.privateField("pendingConfig"))
        assertEquals(false, engine.privateField("chainMode"))
        assertEquals(false, engine.privateBooleanField("activeTunAutoSelect"))
        assertEquals(null, engine.privateField("proxy"))
    }

    @Test
    fun `stop clears runtime state when remote stop throws`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.stopAndWait(any(), 3_000L) } throws IllegalStateException("binder died")
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("pendingConfig", "{}")
        engine.setPrivateField("pendingSocksPort", 49408)
        engine.setPrivateField("activeSocksPort", 49409)
        engine.setPrivateField("chainMode", true)

        engine.stop()

        assertEquals(0, engine.privateIntField("pendingSocksPort"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
        assertEquals(null, engine.privateField("pendingConfig"))
        assertEquals(false, engine.privateField("chainMode"))
        assertEquals(null, engine.privateField("proxy"))
    }

    @Test
    fun `attachTun fails immediately in chain mode`() = runTest {
        val engine = buildEngine()
        engine.setPrivateField("chainMode", true)

        val result = engine.attachTun(42)

        val failure = assertIs<TunAttachResult.Failure>(result)
        assertTrue(failure.reason.contains("chain mode"))
    }

    @Test
    fun `attachTun fails before start when no pending config`() = runTest {
        val engine = buildEngine()

        val result = engine.attachTun(42)

        val failure = assertIs<TunAttachResult.Failure>(result)
        assertTrue(failure.reason.contains("before start"))
    }

    @Test
    fun `attachTun without connected process clears pending runtime state`() = runTest {
        val engine = buildEngine()
        engine.setPrivateField("pendingConfig", "{}")
        engine.setPrivateField("pendingSocksPort", 49408)
        engine.setPrivateField("activeSocksPort", 49409)

        val result = engine.attachTun(42)

        val failure = assertIs<TunAttachResult.Failure>(result)
        assertTrue(failure.reason.contains("not connected"))
        assertEquals(null, engine.privateField("pendingConfig"))
        assertEquals(0, engine.privateIntField("pendingSocksPort"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `attachTun does not block startup on routed probes`() = runTest {
        mockkStatic(ParcelFileDescriptor::class)
        try {
            val engine = buildEngine()
            var calls = 0
            engine.routedProbe = SingboxRoutedProbe {
                calls++
                SingboxHttp204RoutedProbe.LATENCY_FAILED
            }
            val process = mockk<ISingboxEngineProcess>()
            val transportPfd = mockk<ParcelFileDescriptor>(relaxed = true)
            val rawOwner = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(42) } returns transportPfd
            every { ParcelFileDescriptor.adoptFd(42) } returns rawOwner
            every { process.startWithConfig(any(), transportPfd, any(), any()) } returns Unit
            every { process.runtimeRunning() } returns true
            every { process.stopAndWait(any(), 3_000L) } returns true
            engine.setPrivateField("proxy", process)
            engine.setPrivateField("pendingConfig", "{}")
            engine.setPrivateField("pendingSocksPort", 49408)
            engine.setPrivateField("pendingTunAutoSelect", true)

            val result = engine.attachTun(42)

            assertIs<TunAttachResult.Success>(result)
            assertEquals(0, calls)
            verify(exactly = 0) { process.stopAndWait(any(), 3_000L) }
            assertEquals(null, engine.privateField("pendingConfig"))
            assertEquals(0, engine.privateIntField("pendingSocksPort"))
            assertEquals(49408, engine.privateIntField("activeSocksPort"))
            assertEquals(true, engine.privateBooleanField("activeTunAutoSelect"))
            verify(exactly = 1) { transportPfd.close() }
            verify(exactly = 1) { rawOwner.close() }
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun `attachTun returns raw fd ownership when remote runtime fails`() = runTest {
        mockkStatic(ParcelFileDescriptor::class)
        try {
            val engine = buildEngine()
            val process = mockk<ISingboxEngineProcess>()
            val transportPfd = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(42) } returns transportPfd
            every { process.startWithConfig(any(), transportPfd, any(), any()) } returns Unit
            every { process.runtimeRunning() } returns false
            every { process.stopAndWait(any(), 3_000L) } returns true
            engine.setPrivateField("proxy", process)
            engine.setPrivateField("pendingConfig", "{}")
            engine.setPrivateField("pendingSocksPort", 49408)

            val result = engine.attachTun(42)

            assertIs<TunAttachResult.Failure>(result)
            verify(exactly = 1) { transportPfd.close() }
            verify(exactly = 0) { ParcelFileDescriptor.adoptFd(42) }
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun `attachTun keeps successful runtime when raw fd close reports failure`() = runTest {
        mockkStatic(ParcelFileDescriptor::class)
        try {
            val engine = buildEngine()
            val process = mockk<ISingboxEngineProcess>()
            val transportPfd = mockk<ParcelFileDescriptor>(relaxed = true)
            val rawOwner = mockk<ParcelFileDescriptor>()
            every { ParcelFileDescriptor.fromFd(42) } returns transportPfd
            every { ParcelFileDescriptor.adoptFd(42) } returns rawOwner
            every { rawOwner.close() } throws IllegalStateException("close failed")
            every { process.startWithConfig(any(), transportPfd, any(), any()) } returns Unit
            every { process.runtimeRunning() } returns true
            engine.setPrivateField("proxy", process)
            engine.setPrivateField("pendingConfig", "{}")
            engine.setPrivateField("pendingSocksPort", 49408)

            val result = engine.attachTun(42)

            assertIs<TunAttachResult.Success>(result)
            verify(exactly = 1) { transportPfd.close() }
            verify(exactly = 1) { rawOwner.close() }
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun `attachTun succeeds for non auto runtime without routed probe gate`() = runTest {
        mockkStatic(ParcelFileDescriptor::class)
        try {
            val engine = buildEngine()
            engine.routedProbe = SingboxRoutedProbe { SingboxHttp204RoutedProbe.LATENCY_FAILED }
            val process = mockk<ISingboxEngineProcess>()
            val transportPfd = mockk<ParcelFileDescriptor>(relaxed = true)
            val rawOwner = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(42) } returns transportPfd
            every { ParcelFileDescriptor.adoptFd(42) } returns rawOwner
            every { process.startWithConfig(any(), transportPfd, any(), any()) } returns Unit
            every { process.runtimeRunning() } returns true
            every { process.stopAndWait(any(), 3_000L) } returns true
            engine.setPrivateField("proxy", process)
            engine.setPrivateField("pendingConfig", "{}")
            engine.setPrivateField("pendingSocksPort", 49408)
            engine.setPrivateField("pendingTunAutoSelect", false)

            val result = engine.attachTun(42)

            assertIs<TunAttachResult.Success>(result)
            verify(exactly = 0) { process.stopAndWait(any(), 3_000L) }
            assertEquals(null, engine.privateField("pendingConfig"))
            assertEquals(0, engine.privateIntField("pendingSocksPort"))
            assertEquals(49408, engine.privateIntField("activeSocksPort"))
            assertEquals(false, engine.privateBooleanField("activeTunAutoSelect"))
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }
}
