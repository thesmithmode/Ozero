package ru.ozero.enginesingbox

import kotlinx.coroutines.sync.withLock
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.ProbeResult

internal class SingboxEngineHealth(
    private val state: SingboxRuntimeState,
    private val routedProbe: () -> SingboxRoutedProbe,
    private val clearRuntimeState: () -> Unit,
    private val logIpcFailure: (String, Throwable) -> Unit,
) {
    private val localSocksReadiness = SingboxLocalSocksReadiness()

    suspend fun probe(): ProbeResult {
        // A restart can reuse both the Binder and the port. Snapshot under the mutex,
        // then release it before IPC or socket operations.
        val generation: Long
        val p: ISingboxEngineProcess
        val port: Int
        state.lifecycleMutex.withLock {
            generation = state.lifecycleGeneration.get()
            p = state.proxy ?: return ProbeResult.Failure("sing-box process is not connected")
            port = state.activeSocksPort.takeIf { it > 0 }
                ?: return ProbeResult.Failure("sing-box SOCKS probe port is not active")
        }
        PersistentLoggers.debug(TAG, "probe start port=$port chainMode=${state.chainMode}")
        val runtimeRunning = runCatching { p.runtimeRunning() }.getOrElse {
            logConfigException("runtime health check", it)
            return failLocalProbe(generation, "sing-box runtime health check failed")
        }
        if (!runtimeRunning) return failLocalProbe(generation, "sing-box runtime is not running")
        if (!isCurrentLifecycle(generation)) return ProbeResult.Failure("stale sing-box probe")
        if (!localSocksReadiness.handshake(port)) {
            return failLocalProbe(generation, "sing-box SOCKS5 listener is unavailable")
        }
        if (!isCurrentLifecycle(generation)) return ProbeResult.Failure("stale sing-box probe")
        return probeRoute(generation, port)
    }

    private suspend fun probeRoute(generation: Long, port: Int): ProbeResult =
        probeSingboxRoute(
            port = port,
            session = state.manualSession,
            routedProbe = routedProbe,
            isCurrent = { isCurrentLifecycle(generation) },
            chainMode = { state.chainMode },
        )

    private suspend fun failLocalProbe(generation: Long, reason: String): ProbeResult.Failure =
        state.lifecycleMutex.withLock {
            if (!isCurrentLifecycle(generation)) return@withLock ProbeResult.Failure("stale sing-box probe")
            clearRuntimeState()
            ProbeResult.Failure(reason)
        }

    suspend fun awaitReady(): EnginePlugin.ReadyResult {
        val generation = state.lifecycleGeneration.get()
        val session = state.manualSession
        val process = state.proxy ?: return EnginePlugin.ReadyResult.Timeout("sing-box process is not connected").also {
            PersistentLoggers.warn(TAG, "readiness failed generation=$generation stage=process-not-connected")
        }
        val runtimeRunning = runCatching { process.runtimeRunning() }
            .onFailure { logIpcFailure("awaitReady.runtimeRunning", it) }
            .getOrDefault(false)
        if (!runtimeRunning) {
            PersistentLoggers.warn(TAG, "readiness failed generation=$generation stage=runtime-not-running")
            return EnginePlugin.ReadyResult.Timeout("sing-box runtime is not running")
        }
        val port = state.activeSocksPort
        if (!localSocksReadiness.awaitReady(port)) {
            PersistentLoggers.warn(TAG, "readiness failed generation=$generation stage=socks-not-ready port=$port")
            return EnginePlugin.ReadyResult.Timeout("sing-box SOCKS5 listener is not ready")
        }
        if (session != null && probeRoute(generation, port) !is ProbeResult.Success) {
            return EnginePlugin.ReadyResult.Timeout("manual profile route unavailable")
        }
        if (!isCurrentLifecycle(generation) || session !== state.manualSession || port != state.activeSocksPort) {
            return EnginePlugin.ReadyResult.Timeout("stale sing-box readiness")
        }
        return EnginePlugin.ReadyResult.Ready.also {
            PersistentLoggers.debug(TAG, "readiness passed generation=$generation port=$port")
        }
    }

    fun exitNodeStrategy(): ExitNodeStrategy {
        val port = state.activeSocksPort.takeIf { it > 0 }
        return if (port != null) {
            ExitNodeStrategy.ViaSocks("127.0.0.1", port)
        } else {
            ExitNodeStrategy.Unavailable("sing-box SOCKS probe unavailable")
        }
    }

    private fun isCurrentLifecycle(generation: Long) = state.lifecycleGeneration.get() == generation

    private companion object {
        const val TAG = "SingboxEngine"
    }
}
