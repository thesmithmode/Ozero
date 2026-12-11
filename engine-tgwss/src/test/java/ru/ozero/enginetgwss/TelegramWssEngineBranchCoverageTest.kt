package ru.ozero.enginetgwss

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TelegramWssEngineBranchCoverageTest {
    @Test
    fun `successful fallback with an invalid port is stopped before listener setup`() = runTest {
        val warp = warp(StartResult.Success(0))
        val engine = engine(warp)

        val failure = assertIs<StartResult.Failure>(engine.start(EngineConfig.TelegramWss(), Upstream.None))

        assertEquals("WARP fallback could not start", failure.reason)
        coVerify(exactly = 1) { warp.stop() }
    }

    @Test
    fun `cancellation during WARP startup is propagated and still cleans up`() = runTest {
        val warp = warp()
        val cancelled = CancellationException("startup cancelled")
        coEvery { warp.start(EngineConfig.WarpProxy(), Upstream.None) } throws cancelled
        val engine = engine(warp)

        val thrown = try {
            engine.start(EngineConfig.TelegramWss(), Upstream.None)
            null
        } catch (failure: CancellationException) {
            failure
        }
        assertEquals(cancelled, thrown)
        coVerify(exactly = 1) { warp.stop() }
    }

    @Test
    fun `probe reports routed WARP exceptions without losing their cause`() = runTest {
        val engine = engine(routeProbe = { throw IOException("route probe failed") })
        try {
            assertIs<StartResult.Success>(engine.start(EngineConfig.TelegramWss(), Upstream.None))

            val failure = assertIs<ProbeResult.Failure>(engine.probe())
            assertEquals("Telegram WSS unavailable", failure.reason)
            assertIs<IOException>(failure.cause)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `probe fails if the session is stopped while the WARP route is being checked`() = runTest {
        lateinit var engine: TelegramWssEngine
        val warp = warp()
        engine = TelegramWssEngine(
            warp,
            { port, _ -> TelegramWssProxy(FakeTelegramWebSockets(), WarpSocksRelay(port)) {} },
            { engine.stop(); true },
        )
        assertIs<StartResult.Success>(engine.start(EngineConfig.TelegramWss(), Upstream.None))

        val failure = assertIs<ProbeResult.Failure>(engine.probe())

        assertEquals("WARP TCP/UDP fallback unavailable", failure.reason)
        coVerify(exactly = 1) { warp.stop() }
    }

    private fun warp(startResult: StartResult = StartResult.Success(10811)): EnginePlugin =
        mockk<EnginePlugin>(relaxed = true).also { warp ->
            coEvery { warp.start(EngineConfig.WarpProxy(), Upstream.None) } returns startResult
            coEvery { warp.awaitReady() } returns EnginePlugin.ReadyResult.Ready
        }

    private fun engine(routeProbe: suspend (Int) -> Boolean = { true }): TelegramWssEngine {
        val warp = warp()
        return engine(warp, routeProbe)
    }

    private fun engine(warp: EnginePlugin, routeProbe: suspend (Int) -> Boolean = { true }) =
        TelegramWssEngine(
            warp,
            { port, _ -> TelegramWssProxy(FakeTelegramWebSockets(), WarpSocksRelay(port)) {} },
            routeProbe,
        )
}
