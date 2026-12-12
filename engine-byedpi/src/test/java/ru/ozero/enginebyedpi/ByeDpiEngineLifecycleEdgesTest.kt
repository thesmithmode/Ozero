package ru.ozero.enginebyedpi

import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import ru.ozero.enginescore.ByeDpiArgs
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.settings.SettingsModel
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@ResourceLock("ByeDpiProxy.Companion")
class ByeDpiEngineLifecycleEdgesTest {
    private val proxy = mockk<ByeDpiProxyContract>(relaxed = true)
    private val config = EngineConfig.ByeDpi(socksPort = 19033)
    private val lane = TestCoroutineScheduler()

    private fun engine(probe: suspend () -> Long = { 1L }) = ByeDpiEngine(
        proxy = proxy,
        socksProbe = { _, _, _ -> probe() },
        readyTotalTimeoutMs = 2000,
        portFreeChecker = { true },
        testDispatcherOverride = StandardTestDispatcher(lane),
    )

    private fun withLibrary(block: () -> Unit) {
        mockkObject(ByeDpiProxy.Companion) {
            justRun { ByeDpiProxy.loadOnce() }
            every { ByeDpiProxy.libraryLoaded } returns true
            block()
        }
    }

    @Test
    fun unrelatedConfigurationIsRejectedBeforeOpeningAnyListener() = runTest {
        val error = assertFailsWith<IllegalArgumentException> { engine().start(EngineConfig.Warp) }
        assertTrue(error.message.orEmpty().contains("EngineConfig.ByeDpi"))
        verify(exactly = 0) { proxy.startProxy(any()) }
    }

    @Test
    fun tooManyWinningTokensFallBackToDefaultsAndTheLimitItselfIsPreserved() {
        val accepted = List(ByeDpiArgs.MAX_TOKENS) { "-K" }.joinToString(" ")
        val engine = engine()
        fun args(value: String): String {
            val settings = SettingsModel(byedpiUseUiMode = false, byedpiWinningArgs = value)
            return assertIs<EngineConfig.ByeDpi>(engine.buildManualConfig(settings)).args
        }
        assertEquals(accepted, args(accepted))
        assertEquals(config.args, args("$accepted -Y"))
    }

    @Test
    fun successfulProbeCannotPublishPortWhenNativeLoopExitsDuringStabilityWindow() = withLibrary {
        runTest {
            val engine = engine {
                lane.runCurrent()
                1L
            }
            val failed = assertIs<StartResult.Failure>(engine.start(config))
            assertTrue(failed.reason.contains("19033"))
            assertIs<ProbeResult.Failure>(engine.probe())
            verify(exactly = 1) { proxy.startProxy(any()) }
            verify(exactly = 0) { proxy.stopProxy() }
            verify(exactly = 1) { proxy.forceClose() }
        }
    }

    @Test
    fun readinessTimeoutStillForcesReleaseWhenStopThrows() = withLibrary {
        runTest {
            every { proxy.stopProxy() } answers {
                lane.runCurrent()
                error("stop failed")
            }
            val engine = engine { error("not ready") }
            assertIs<StartResult.Failure>(engine.start(config))
            assertIs<ProbeResult.Failure>(engine.probe())
            verify(exactly = 1) { proxy.stopProxy() }
            verify(exactly = 1) { proxy.forceClose() }
        }
    }

    @Test
    fun restartSurvivesBothCleanupFailuresAndSkipsStopForAlreadyCompletedJob() = withLibrary {
        runBlocking {
            val engine = engine()
            every { proxy.stopProxy() } answers {
                lane.runCurrent()
                error("old listener exited")
            }
            every { proxy.forceClose() } throws IllegalStateException("already closed")
            try {
                assertIs<StartResult.Success>(engine.start(config))
                val second = assertIs<StartResult.Success>(engine.start(config.copy(socksPort = 19034)))
                assertEquals(19034, second.socksPort)
                lane.runCurrent()
                assertIs<ProbeResult.Failure>(engine.probe())
                val third = assertIs<StartResult.Success>(engine.start(config.copy(socksPort = 19035)))
                assertEquals(19035, third.socksPort)
                verify(exactly = 1) { proxy.stopProxy() }
                verify(exactly = 2) { proxy.forceClose() }
            } finally {
                lane.runCurrent()
                engine.stop()
            }
            verify(exactly = 3) { proxy.startProxy(any()) }
            assertIs<ProbeResult.Failure>(engine.probe())
        }
    }
}
