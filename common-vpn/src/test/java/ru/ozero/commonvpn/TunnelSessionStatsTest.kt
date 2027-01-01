package ru.ozero.commonvpn

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

class TunnelSessionStatsTest {
    @Test
    fun repeatedStartForTheActiveEndpointPreservesTrafficAccounting() {
        val tunnel = TunnelController()
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        tunnel.onEngineStarted(EngineId.WARP, 1080)
        val sessionAnchor = assertNotNull(tunnel.connectedSession.value).elapsedStartMs
        tunnel.updateStats(TunnelStats(1, 100, 1, 200, 1_000))
        tunnel.updateStats(TunnelStats(3, 600, 8, 2_200, 2_000))
        repeat(2) { tunnel.onEngineStarted(EngineId.WARP, 1080) }
        tunnel.updateStats(TunnelStats(4, 700, 9, 2_350, 3_000))
        assertEquals(600L, tunnel.stats.value?.txBytes)
        assertEquals(2_150L, tunnel.stats.value?.rxBytes)
        assertEquals(sessionAnchor, tunnel.stats.value?.sessionStartElapsedMs)
    }

    @Test
    fun elapsedAnchorIsIssuedOnlyForANewAcceptedConnectedSession() {
        val tunnel = TunnelController()
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        assertNull(tunnel.onEngineStarted(EngineId.BYEDPI, 1080))
        val first = assertNotNull(tunnel.onEngineStarted(EngineId.WARP, 1080))
        assertSame(first, tunnel.connectedSession.value)
        assertNull(tunnel.onEngineStarted(EngineId.WARP, 1080))
        assertSame(first, tunnel.connectedSession.value)
        tunnel.onDisconnecting()
        assertNull(tunnel.onEngineStarted(EngineId.WARP, 1080))
        tunnel.reset()

        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        val second = assertNotNull(tunnel.onEngineStarted(EngineId.WARP, 1080))
        assertNotSame(first, second)
        assertSame(second, tunnel.connectedSession.value)
    }

    @Test
    fun delayedFailedSessionReceiptKeepsItsOwnBytesAndTheUnmeasuredReplacementClaimsNone() = runTest {
        val receipts = mutableMapOf<Long, Pair<Long, Long>>()
        val recorder = object : SessionStatsRecorder by SessionStatsRecorder.NoOp {
            override suspend fun endSession(
                id: Long,
                endedAt: Long,
                rxBytes: Long,
                txBytes: Long,
                durationMs: Long,
                status: SessionStatsRecorder.Status,
            ) {
                receipts[id] = rxBytes to txBytes
            }
        }
        val tunnel = TunnelController()
        fun connect() {
            tunnel.onProbing(EngineId.WARP)
            tunnel.onConnecting(EngineId.WARP)
            tunnel.onEngineStarted(EngineId.WARP, 1080)
        }
        fun receipt(id: Long, status: SessionStatsRecorder.Status) = requireNotNull(
            recorder.claimSessionEnd(AtomicReference(id), AtomicReference(0L), tunnel, status),
        )
        connect()
        tunnel.updateStats(TunnelStats(1, 100, 1, 200, 1_000))
        tunnel.updateStats(TunnelStats(3, 600, 8, 2_200, 2_000))
        tunnel.onEngineDied(EngineId.WARP, "session ended")
        val failed = receipt(1L, SessionStatsRecorder.Status.FAILED)
        connect()
        val replacement = receipt(2L, SessionStatsRecorder.Status.DISCONNECTED)
        replacement()
        failed()
        assertEquals(mapOf(1L to (2_000L to 500L), 2L to (0L to 0L)), receipts)
    }
}
