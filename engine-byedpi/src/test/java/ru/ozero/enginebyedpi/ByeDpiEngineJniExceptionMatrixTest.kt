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
}
