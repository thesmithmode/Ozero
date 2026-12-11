package ru.ozero.enginetgwss

import android.content.Context
import android.net.ConnectivityManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class TelegramWssEngineBranchCoverageTest {
    @Test
    fun `successful fallback with an invalid port is stopped before listener setup`() = runTest {
        val warp = warp(StartResult.Success(0))
        val engine = engine(warp)

        val failure = assertIs<StartResult.Failure>(engine.start(EngineConfig.TelegramWss(0), Upstream.None))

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
            engine.start(EngineConfig.TelegramWss(0), Upstream.None)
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
            assertIs<StartResult.Success>(engine.start(EngineConfig.TelegramWss(0), Upstream.None))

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
            {
                engine.stop()
                true
            },
        )
        assertIs<StartResult.Success>(engine.start(EngineConfig.TelegramWss(0), Upstream.None))

        val failure = assertIs<ProbeResult.Failure>(engine.probe())

        assertEquals("WARP TCP/UDP fallback unavailable", failure.reason)
        coVerify(exactly = 1) { warp.stop() }
    }

    @Test
    fun `production listener can start and stop in both tunnel modes without a network`() = runTest {
        val context = mockk<Context>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns null
        val warp = warp()
        val engine = TelegramWssEngine(context, warp)
        assertEquals(3500L, engine.stopTimeoutMs())
        for (tunnel in listOf(true, false)) {
            try {
                val config = EngineConfig.TelegramWss(0, tunnel)
                assertIs<StartResult.Success>(engine.start(config, Upstream.None))
            } finally {
                engine.stop()
            }
        }
        coVerify(exactly = 2) { warp.stop() }
    }

    @Test
    fun `cancellation during binding closes the proxy and stops WARP`() = runTest {
        val warp = warp()
        val proxy = mockk<TelegramWssProxy>(relaxed = true)
        every { proxy.start(any()) } throws CancellationException("cancelled while binding")
        val engine = TelegramWssEngine(warp, { _, _ -> proxy }, { true })

        assertFailsWith<CancellationException> { engine.start(EngineConfig.TelegramWss(0), Upstream.None) }

        verify(exactly = 1) { proxy.close() }
        coVerify(exactly = 1) { warp.stop() }
        assertIs<ProbeResult.Failure>(engine.probe())
    }

    @Test
    fun `failed proxy shutdown during startup rollback still releases WARP`() = runTest {
        val warp = warp()
        val proxy = mockk<TelegramWssProxy>()
        every { proxy.start(any()) } throws IOException("bind")
        every { proxy.close() } throws IOException("close")
        val engine = TelegramWssEngine(warp, { _, _ -> proxy }, { true })

        val failure = assertFailsWith<IOException> { engine.start(EngineConfig.TelegramWss(0), Upstream.None) }

        assertEquals("close", failure.message)
        coVerify(exactly = 1) { warp.stop() }
        assertIs<ProbeResult.Failure>(engine.probe())
    }

    @Test
    fun `cancellation during route probe propagates without ending the active session`() = runTest {
        val engine = engine(routeProbe = { throw CancellationException("route cancelled") })
        try {
            assertIs<StartResult.Success>(engine.start(EngineConfig.TelegramWss(0), Upstream.None))
            val failure = assertFailsWith<CancellationException> { engine.probe() }
            assertEquals("route cancelled", failure.message)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `a successful upgrade from a stopped session is discarded`() = runTest {
        val warp = warp()
        lateinit var engine: TelegramWssEngine
        val endpoints = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                val attempt = FakeTelegramWebSockets().newWebSocket(request, listener)
                runBlocking { engine.stop() }
                return attempt
            }
        }
        engine = TelegramWssEngine(warp, { _, _ -> TelegramWssProxy(endpoints) {} }, { true })
        try {
            assertIs<StartResult.Success>(engine.start(EngineConfig.TelegramWss(0), Upstream.None))
            val failure = assertIs<ProbeResult.Failure>(engine.probe())
            assertEquals("Telegram WSS session changed", failure.reason)
        } finally {
            engine.stop()
        }
        coVerify(exactly = 1) { warp.stop() }
    }

    @Test
    fun `startup waits for asynchronous cleanup at each failing stage`() = runTest {
        val warp = warp()
        var stops = 0
        coEvery { warp.stop() } coAnswers {
            yield()
            stops++
            Unit
        }
        val engine = engine(warp)
        val config = EngineConfig.TelegramWss(0)
        coEvery { warp.start(EngineConfig.WarpProxy(), Upstream.None) } returns StartResult.Failure("offline")
        assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertEquals(1, stops)

        coEvery { warp.start(EngineConfig.WarpProxy(), Upstream.None) } returns StartResult.Success(10811)
        coEvery { warp.awaitReady() } returns EnginePlugin.ReadyResult.Timeout("offline")
        assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertEquals(2, stops)

        coEvery { warp.awaitReady() } throws IOException("unavailable")
        val failed = assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertEquals("Telegram WSS failed to check WARP fallback readiness: IOException", failed.reason)
        assertEquals(3, stops)

        coEvery { warp.awaitReady() } throws CancellationException("cancelled")
        assertFailsWith<CancellationException> { engine.start(config, Upstream.None) }
        assertEquals(4, stops)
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
