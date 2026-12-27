package ru.ozero.enginescore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ChainOrchestrator(
    private val engines: Set<EnginePlugin>,
) {
    private val started = mutableListOf<EnginePlugin>()
    private val pendingCleanup = mutableListOf<EnginePlugin>()
    private var retryCleanupRequired = false
    private val mutex = Mutex()

    suspend fun start(steps: List<ChainStep>): ChainResult = mutex.withLock {
        require(steps.isNotEmpty()) { "ChainOrchestrator.start: steps empty — single-engine = chain of 1" }

        if (synchronized(started) { pendingCleanup.isNotEmpty() }) {
            return@withLock ChainResult.Failure(0, "previous chain still requires cleanup", 0)
        }
        var upstream: Upstream = Upstream.None
        var lastSocksPort = 0

        steps.forEachIndexed { idx, step ->
            val plugin = engines.firstOrNull { it.id == step.engineId }
                ?: return@withLock rollback(idx, "engine ${step.engineId} not found in registry")
            val rejected = validateStep(plugin, steps.size, idx, upstream)
            if (rejected != null) return@withLock rejected
            // A failed or cancelled start may already have acquired resources.
            synchronized(started) { pendingCleanup.add(plugin) }
            val r = try {
                PersistentLoggers.debug(TAG, "step[$idx] ${step.engineId} start upstream=$upstream")
                plugin.start(step.config, upstream)
            } catch (ce: CancellationException) {
                PersistentLoggers.warn(TAG, "step $idx ${step.engineId} cancelled, rollback")
                withContext(NonCancellable) { stopInternal() }
                throw ce
            } catch (t: Throwable) {
                PersistentLoggers.error(TAG, "step $idx ${step.engineId} threw: ${t.javaClass.simpleName}")
                return@withLock rollback(idx, "step $idx ${step.engineId} failed")
            }
            when (r) {
                is StartResult.Failure -> {
                    PersistentLoggers.warn(TAG, "step $idx ${step.engineId} failed")
                    return@withLock rollback(idx, r.reason)
                }
                is StartResult.Success -> {
                    val failure = recordStarted(plugin, steps.size, idx, r.socksPort)
                    if (failure != null) return@withLock failure
                    lastSocksPort = r.socksPort
                    upstream = Upstream.Socks5(host = LOOPBACK, port = r.socksPort)
                    PersistentLoggers.info(TAG, "step[$idx] ${step.engineId} success socksPort=${r.socksPort}")
                }
            }
        }
        ChainResult.Success(finalSocksPort = lastSocksPort)
    }

    private suspend fun validateStep(
        plugin: EnginePlugin,
        stepCount: Int,
        idx: Int,
        upstream: Upstream,
    ): ChainResult.Failure? {
        if (stepCount > 1 && idx == 0 && !plugin.capabilities.providesLocalSocksWithoutUpstream) {
            PersistentLoggers.warn(TAG, "step $idx ${plugin.id} has no standalone local SOCKS port")
            return rollback(
                idx,
                "engine ${plugin.id} has no standalone local SOCKS port for chain head",
            )
        }
        if (upstream !is Upstream.None && !plugin.capabilities.supportsUpstreamSocks) {
            PersistentLoggers.warn(TAG, "step $idx ${plugin.id} cannot accept upstream — terminal-only engine")
            return rollback(
                idx,
                "engine ${plugin.id} terminal-only (supportsUpstreamSocks=false), " +
                    "can only be head of chain or standalone",
            )
        }
        if (stepCount > 1 && !plugin.capabilities.providesLocalSocks) {
            PersistentLoggers.warn(TAG, "step $idx ${plugin.id} has no local SOCKS capability")
            return rollback(idx, "engine ${plugin.id} has no local SOCKS port for chain")
        }
        return null
    }

    private suspend fun recordStarted(
        plugin: EnginePlugin,
        stepCount: Int,
        index: Int,
        socksPort: Int,
    ): ChainResult.Failure? {
        synchronized(started) {
            pendingCleanup.remove(plugin)
            started.add(plugin)
        }
        if (stepCount > 1 && socksPort <= 0) {
            PersistentLoggers.warn(TAG, "step $index ${plugin.id} has no local SOCKS port for chain")
            return rollback(index, "engine ${plugin.id} has no local SOCKS port for chain")
        }
        return null
    }

    suspend fun stop() {
        mutex.withLock {
            if (!retryCleanupRequired) pendingCleanup.clear()
            try {
                val stopped = stopInternal()
                if (retryCleanupRequired && stopped) retryCleanupRequired = false
            } finally {
                if (!retryCleanupRequired) pendingCleanup.clear()
            }
        }
    }

    /** A retry may proceed only when every owned chain element was stopped successfully. */
    suspend fun stopForRetry(): Boolean = mutex.withLock {
        if (pendingCleanup.isNotEmpty()) {
            retryCleanupRequired = true
            return@withLock false
        }
        retryCleanupRequired = true
        stopInternal().also { retryCleanupRequired = !it }
    }

    fun activeEngines(): List<EnginePlugin> = synchronized(started) { started.toList() }

    private suspend fun rollback(failedAt: Int, reason: String): ChainResult.Failure {
        val rolledBack = synchronized(started) { started.size }
        stopInternal()
        return ChainResult.Failure(failedAtIndex = failedAt, reason = reason, rolledBack = rolledBack)
    }

    private suspend fun stopInternal(): Boolean {
        val snapshot = synchronized(started) {
            pendingCleanup.addAll(started.asReversed())
            started.clear()
            pendingCleanup.toList()
        }
        snapshot.forEach { plugin ->
            try {
                val timeoutMs = plugin.stopTimeoutMs()
                val completed = withTimeoutOrNull(timeoutMs) {
                    plugin.stop()
                    plugin.isStoppedForRetry()
                } ?: false
                if (completed) {
                    synchronized(started) { pendingCleanup.remove(plugin) }
                } else {
                    PersistentLoggers.warn(
                        TAG,
                        "stop ${plugin.id} not confirmed within ${timeoutMs}ms — retry blocked",
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                PersistentLoggers.warn(TAG, "stop ${plugin.id} threw: ${t.javaClass.simpleName}")
            }
        }
        return synchronized(started) { pendingCleanup.isEmpty() }
    }

    private companion object {
        const val TAG = "ChainOrchestrator"
        const val LOOPBACK = "127.0.0.1"
    }
}
