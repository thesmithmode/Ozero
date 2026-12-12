package ru.ozero.enginebyedpi

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@ResourceLock("ByeDpiProxy.Companion")
class ByeDpiEngineJniExceptionMatrixTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `thrown JNI start failure is mapped to StartResult and listener is cleaned up`() = runTest {
        val proxy = mockk<ByeDpiProxy>(relaxed = true)
        mockkObject(ByeDpiProxy.Companion)
        every { ByeDpiProxy.loadOnce() } just runs
        every { ByeDpiProxy.libraryLoaded } returns true
        every { ByeDpiProxy.loadError } returns null
        every { proxy.startProxy(any()) } throws IllegalStateException("JNI bridge failed")

        val engine = ByeDpiEngine(
            proxy = proxy,
            socksProbe = { _, _, _ -> error("Socks readiness probe must not run after JNI exits") },
            readyTotalTimeoutMs = 100,
            testDispatcherOverride = UnconfinedTestDispatcher(testScheduler),
        )

        try {
            val result = engine.start(EngineConfig.ByeDpi(socksPort = 19031))

            val failure = assertIs<StartResult.Failure>(result)
            assertTrue(failure.reason.contains("не открыл socks порт"))
            verify(exactly = 1) { proxy.startProxy(any()) }
            verify(atLeast = 1) { proxy.forceClose() }
        } finally {
            unmockkObject(ByeDpiProxy.Companion)
        }
    }

    @Test
    fun `exhausted rotation checks the OS assigned fallback before starting native code`() = runTest {
        val checked = mutableListOf<Int>()
        val proxy = mockk<ByeDpiProxy>(relaxed = true)
        val engine = ByeDpiEngine(
            proxy = proxy,
            portFreeChecker = {
                checked += it
                false
            },
        )
        mockkObject(ByeDpiProxy.Companion)
        try {
            every { ByeDpiProxy.loadOnce() } just runs
            every { ByeDpiProxy.libraryLoaded } returns true

            val result = engine.start(EngineConfig.ByeDpi(socksPort = ByeDpiEngine.AUTO_ROTATE_PORT))

            val ports = List(ByeDpiEngine.PORT_ROTATION_RANGE) { ByeDpiEngine.PORT_ROTATION_BASE + it }
            assertEquals(ports, checked.dropLast(1))
            assertTrue(checked.last() in 1..65535)
            assertTrue(assertIs<StartResult.Failure>(result).reason.contains(checked.last().toString()))
            verify(exactly = 0) { proxy.startProxy(any()) }
        } finally {
            unmockkObject(ByeDpiProxy.Companion)
        }
    }

    @Test
    fun `stop retries force close after both native cleanup calls throw`() = runTest {
        val proxy = mockk<ByeDpiProxy>()
        every { proxy.stopProxy() } throws IllegalStateException("stop")
        every { proxy.forceClose() } throws IllegalStateException("close")
        val engine = ByeDpiEngine(proxy)

        engine.stop()

        verify(exactly = 1) { proxy.stopProxy() }
        verify(exactly = 2) { proxy.forceClose() }
        assertIs<ru.ozero.enginescore.ProbeResult.Failure>(engine.probe())
        Unit
    }

    @Test
    fun `repeated native loader calls retain the original result and diagnostic`() {
        ByeDpiProxy.loadOnce()
        val loaded = ByeDpiProxy.libraryLoaded
        val error = ByeDpiProxy.loadError

        ByeDpiProxy.loadOnce()

        assertEquals(loaded, ByeDpiProxy.libraryLoaded)
        assertEquals(error, ByeDpiProxy.loadError)
        assertEquals(loaded, error == null)
        if (!loaded) assertTrue(!error.isNullOrBlank())
    }
}
