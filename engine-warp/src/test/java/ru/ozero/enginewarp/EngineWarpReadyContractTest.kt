package ru.ozero.enginewarp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.IpProbeRoute
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.Upstream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class EngineWarpReadyContractTest {

    @Test
    fun `awaitReady возвращает Ready немедленно когда handshake уже выполнен`() = runTest {
        val calls = AtomicInteger(0)
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig,
            handshakeChecker = { _, _ ->
                calls.incrementAndGet()
                true
            },
        )
        e.start(EngineConfig.Warp, Upstream.None)
        val result = e.awaitReady()
        assertEquals(EnginePlugin.ReadyResult.Ready, result, "handshake ok → Ready")
        assertTrue(calls.get() >= 1, "handshakeChecker должен быть вызван хотя бы раз")
    }

    @Test
    fun `awaitReady Ready устанавливает activeConnections=1 — без amber flash`() = runTest {
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig,
            handshakeChecker = { _, _ -> true },
        )
        e.start(EngineConfig.Warp, Upstream.None)
        assertEquals(0, e.stats().first().activeConnections, "до awaitReady connections=0")
        val result = e.awaitReady()
        assertEquals(EnginePlugin.ReadyResult.Ready, result)
        assertEquals(
            1,
            e.stats().first().activeConnections,
            "awaitReady Ready обязан ставить activeConnections=1 сразу — " +
                "без этого UI кратковременно показывает amber dot (0 connections) до первого stats poll. " +
                "Регрессия 2026-05-26: WARP amber flash fix.",
        )
    }

    @Test
    fun `awaitReady Timeout не устанавливает activeConnections`() = runTest {
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig,
            handshakeChecker = { _, _ -> false },
            warpReadyTimeoutMs = 200L,
            warpReadyPollMs = 50L,
        )
        e.start(EngineConfig.Warp, Upstream.None)
        e.awaitReady()
        assertEquals(
            0,
            e.stats().first().activeConnections,
            "при Timeout activeConnections остаётся 0 — handshake не состоялся",
        )
    }

    @Test
    fun `awaitReady возвращает Ready после ожидания пока handshake не завершится`() = runTest {
        val calls = AtomicInteger(0)
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig,
            handshakeChecker = { _, _ -> calls.incrementAndGet() >= 3 },
            warpReadyTimeoutMs = 5_000L,
            warpReadyPollMs = 50L,
        )
        e.start(EngineConfig.Warp, Upstream.None)
        val result = e.awaitReady()
        assertEquals(EnginePlugin.ReadyResult.Ready, result, "eventual handshake → Ready")
        assertTrue(calls.get() >= 3, "awaitReady должен опросить хотя бы 3 раза, calls=${calls.get()}")
    }

    @Test
    fun `awaitReady возвращает Timeout по истечении срока — не маскирует как Ready`() = runTest {
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig,
            handshakeChecker = { _, _ -> false },
            warpReadyTimeoutMs = 300L,
            warpReadyPollMs = 50L,
        )
        e.start(EngineConfig.Warp, Upstream.None)
        val result = try {
            e.awaitReady()
        } catch (_: Throwable) {
            fail("awaitReady не должен бросать исключение при таймауте")
        }
        val timeout = assertIs<EnginePlugin.ReadyResult.Timeout>(
            result,
            "timeout обязан вернуть Timeout (root fix #59)",
        )
        assertTrue(
            timeout.reason.contains("WARP"),
            "reason должен содержать имя движка, было: ${timeout.reason}",
        )
        assertTrue(
            timeout.reason.contains("300"),
            "reason должен содержать timeout ms, было: ${timeout.reason}",
        )
    }

    @Test
    fun `awaitReady возвращает Timeout если handshakeChecker всегда кидает исключение`() = runTest {
        val (e, _, _) = warpContractEngine(
            activeConfig = warpContractSampleConfig,
            handshakeChecker = { _, _ -> throw IllegalStateException("uapi unavailable") },
            warpReadyTimeoutMs = 300L,
            warpReadyPollMs = 50L,
        )
        e.start(EngineConfig.Warp, Upstream.None)
        val result = try {
            e.awaitReady()
        } catch (_: Throwable) {
            fail("awaitReady не должен пробрасывать исключения из handshakeChecker")
        }
        assertIs<EnginePlugin.ReadyResult.Timeout>(
            result,
            "handshake throw → Timeout (root fix #59)",
        )
    }
}
