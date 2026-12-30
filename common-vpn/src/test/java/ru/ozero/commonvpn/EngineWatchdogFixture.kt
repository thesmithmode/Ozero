package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
abstract class EngineWatchdogFixture {
    protected fun TestScope.watchdog(
        scope: CoroutineScope = backgroundScope,
        healthMonitor: HealthMonitor = HealthMonitor(),
        plugins: Set<EnginePlugin> = emptySet(),
        chain: ChainOrchestrator = mockk(relaxed = true),
        notificationFactory: OzeroNotificationFactory = mockk(relaxed = true),
        controller: TunnelController,
        tunFd: ParcelFileDescriptor?,
        lockdownFd: ParcelFileDescriptor? = null,
        statsJob: Job? = null,
        killswitch: Boolean,
        stopping: Boolean = false,
        stopCount: AtomicReference<Int> = AtomicReference(0),
        tunnelGateway: HevTunnelGateway = mockk(relaxed = true),
        retry: (EngineId) -> Boolean = { false },
    ): EngineWatchdogCoordinator {
        coEvery { chain.stop() } returns Unit
        every { notificationFactory.notifyStats(any()) } returns Unit
        return EngineWatchdogCoordinator(
            scope = scope,
            healthMonitor = healthMonitor,
            enginePlugins = plugins,
            tunnelController = controller,
            chainOrchestrator = chain,
            tunnelGateway = tunnelGateway,
            notificationFactory = notificationFactory,
            tunFdRef = AtomicReference(tunFd),
            lockdownStartupFdRef = AtomicReference(lockdownFd),
            statsJobRef = AtomicReference(statsJob),
            stopping = AtomicBoolean(stopping),
            starting = AtomicBoolean(true),
            killswitchProvider = { killswitch },
            stopVpnRequest = { stopCount.updateAndGet { it + 1 } },
            retryConfirmedFailure = retry,
        )
    }

    @Suppress("UNCHECKED_CAST")
    protected fun EngineWatchdogCoordinator.currentJob(fieldName: String): Job {
        val field = EngineWatchdogCoordinator::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
        return (field.get(this) as AtomicReference<Job?>).get()!!
    }

    protected fun connectedController(engineId: EngineId): TunnelController = TunnelController().apply {
        onProbing(engineId)
        onConnecting(engineId)
        onEngineStarted(engineId, socksPort = 1080)
    }

    protected fun stagnantController(engineId: EngineId): TunnelController {
        var clock = 1_000L
        return TunnelController(StatsStagnationMonitor(nowMs = { clock })).apply {
            onProbing(engineId)
            onConnecting(engineId)
            onEngineStarted(engineId, socksPort = 1080)
            updateStats(stats(txBytes = 100, rxBytes = 100, timestampMs = 1))
            clock += StatsStagnationMonitor.STAGNATION_THRESHOLD_MS
            updateStats(stats(txBytes = 100, rxBytes = 100, timestampMs = 2))
        }
    }

    protected fun TestScope.degradingHealthMonitor(): HealthMonitor = HealthMonitor(
        intervalMs = 1,
        failuresBeforeDegraded = 1,
        dispatcher = StandardTestDispatcher(testScheduler),
        probe = { _, _, _ -> error("down") },
    )

    protected fun stats(txBytes: Long, rxBytes: Long, timestampMs: Long): TunnelStats = TunnelStats(
        txPackets = txBytes,
        txBytes = txBytes,
        rxPackets = rxBytes,
        rxBytes = rxBytes,
        timestampMs = timestampMs,
    )

    protected class FakeWatchdogPlugin(
        override val id: EngineId = EngineId.WARP,
        private val stats: List<EngineStats> = listOf(EngineStats(activeConnections = 0)),
        private val recoverResults: List<EnginePlugin.RecoverResult> = emptyList(),
        private val policy: EnginePlugin.PeerWatchdogPolicy = EnginePlugin.PeerWatchdogPolicy(),
        private val recoverThrows: Boolean = false,
        private val statsThrows: Boolean = false,
        private val probeResults: List<ProbeResult> = listOf(ProbeResult.Success(1)),
        private val probeThrows: Boolean = false,
    ) : EnginePlugin {
        override val capabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = true,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
        )
        var recoverCalls = 0
            private set
        var probeCalls = 0
            private set
        private var statsCalls = 0

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult =
            StartResult.Success(1080)

        override suspend fun stop() = Unit
        override suspend fun probe(): ProbeResult {
            probeCalls++
            if (probeThrows) error("probe down")
            val index = (probeCalls - 1).coerceAtMost(probeResults.lastIndex)
            return probeResults[index]
        }

        override fun peerWatchdogPolicy(): EnginePlugin.PeerWatchdogPolicy = policy

        override fun stats(): Flow<EngineStats> {
            if (statsThrows) error("stats down")
            val index = statsCalls.coerceAtMost(stats.lastIndex)
            statsCalls++
            return flowOf(stats[index])
        }

        override suspend fun recover(): EnginePlugin.RecoverResult {
            recoverCalls++
            if (recoverThrows) error("recover down")
            val index = (recoverCalls - 1).coerceAtMost(recoverResults.lastIndex)
            return recoverResults.getOrElse(index) { EnginePlugin.RecoverResult.Success }
        }
    }
}
