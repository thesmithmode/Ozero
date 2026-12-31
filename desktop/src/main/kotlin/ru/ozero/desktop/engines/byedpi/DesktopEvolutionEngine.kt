package ru.ozero.desktop.engines.byedpi

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import ru.ozero.enginebyedpi.strategy.ProbeResult as SiteProbe
import ru.ozero.enginebyedpi.strategy.SocksProbeClient
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream

internal class DesktopStrategyTrial(
    val port: Int,
    val measure: () -> DesktopByeDpiStrategyResult,
    private val release: () -> Unit,
) : AutoCloseable {
    override fun close() = release()
}

/** One native desktop listener and one bounded batch of site measurements per chromosome. */
internal class DesktopEvolutionEngine(
    private val cancelled: () -> Boolean,
    private val open: (DesktopByeDpiStrategyCandidate) -> DesktopStrategyTrial?,
) : EnginePlugin, SocksProbeClient {
    override val id = EngineId.BYEDPI
    override val capabilities = EngineCapabilities(
        supportsTcp = true, supportsUdp = false, supportsDoH = false, localOnly = true,
        requiresServer = false, supportsUpstreamSocks = false,
    )

    private var trial: DesktopStrategyTrial? = null
    private var startedAt = 0L
    private var batch: DesktopByeDpiStrategyResult? = null
    private var stopFailure: Exception? = null
    private val successful = mutableMapOf<String, DesktopByeDpiStrategyResult>()

    override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
        ensureReady()
        check(trial == null && config is EngineConfig.ByeDpi && upstream == Upstream.None)
        val candidate = DesktopByeDpiStrategyCatalog.candidate(config.args)
        val current = open(candidate) ?: return StartResult.Failure(id.name)
        trial = current
        startedAt = System.currentTimeMillis()
        // The helper assigns its own port. The same verified session handles every site.
        val measured = current.measure()
        ensureReady()
        if (measured.startFailed) return StartResult.Failure(id.name)
        batch = measured
        if (measured.successfulSites > 0) successful[config.args] = measured
        return StartResult.Success(current.port)
    }

    override suspend fun probe(site: String): SiteProbe {
        val result = checkNotNull(batch).sites.single { it.host == site }
        return SiteProbe(site, result.successful, result.elapsedMillis, result.status ?: -1)
    }

    override suspend fun probe(): ProbeResult =
        batch?.meanLatencyMillis?.let { ProbeResult.Success(it) } ?: ProbeResult.Failure(id.name)

    override fun stats(): Flow<EngineStats> = flowOf(EngineStats(connectedSince = startedAt))

    override suspend fun stop() = closeTrial()

    fun closeTrial() {
        val current = trial ?: return
        trial = null
        startedAt = 0
        batch = null
        try {
            current.close()
        } catch (failure: Exception) {
            // Evolution treats a failed stop as best effort. Desktop must stop the scan instead.
            stopFailure = failure
            throw failure
        }
    }

    fun ensureReady() {
        stopFailure?.let { throw it }
        if (cancelled()) throw InterruptedException()
    }

    fun measured(command: String): DesktopByeDpiStrategyResult? = successful[command]
}
