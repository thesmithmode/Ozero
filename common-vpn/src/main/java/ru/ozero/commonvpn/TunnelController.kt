package ru.ozero.commonvpn

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers

class TunnelController(
    private val stagnationMonitor: StatsStagnationMonitor = StatsStagnationMonitor(),
    private val watchdogScope: CoroutineScope? = null,
    private val switchingTimeoutMs: Long = SWITCHING_TIMEOUT_MS,
) {

    private val _state = MutableStateFlow<TunnelState>(TunnelState.Idle)
    val state: StateFlow<TunnelState> = _state.asStateFlow()

    // Unlike the UI state, two connections using the same engine and port are distinct sessions.
    class ConnectedSession internal constructor(
        val engineId: EngineId,
        val socksPort: Int,
        internal val elapsedStartMs: Long,
    )
    private val _connectedSession = MutableStateFlow<ConnectedSession?>(null)
    val connectedSession: StateFlow<ConnectedSession?> = _connectedSession.asStateFlow()
    private val _stats = MutableStateFlow<TunnelStats?>(null)
    val stats: StateFlow<TunnelStats?> = _stats.asStateFlow()
    private val _rawStats = MutableStateFlow<TunnelStats?>(null)
    val rawStats: StateFlow<TunnelStats?> = _rawStats.asStateFlow()
    private val _stagnant = MutableStateFlow(false)
    val stagnant: StateFlow<Boolean> = _stagnant.asStateFlow()
    private val _killswitchActive = MutableStateFlow(false)
    val killswitchActive: StateFlow<Boolean> = _killswitchActive.asStateFlow()
    private val _switching = MutableStateFlow<SwitchingTransition?>(null)
    val switching: StateFlow<SwitchingTransition?> = _switching.asStateFlow()
    private val lock = Any()
    private var failureAttemptEpoch = 0L
    private var socksRoute: TunnelSocksRoute? = null
    private var switchingWatchdogJob: Job? = null
    private var switchingUiOwner: Any? = null
    private var switchingGeneration = 0L
    private var sessionStartMs: Long = 0L
    private var prevTxBytes: Long = 0L
    private var prevRxBytes: Long = 0L
    private var prevTimestampMs: Long = 0L
    private var sessionBaseline: TunnelStats? = null
    private var smoothedBpsIn: Double = 0.0
    private var smoothedBpsOut: Double = 0.0

    internal val failureOwnership = FailureOwnership()

    internal class FailureAttempt(val epoch: Long, val state: TunnelState)

    internal inner class FailureOwnership {
        fun capture(): FailureAttempt = synchronized(lock) { FailureAttempt(failureAttemptEpoch, _state.value) }

        fun record(expected: FailureAttempt, engineId: EngineId, reason: String): TunnelState.Failed? =
            synchronized(lock) {
                val current = _state.value
                if (expected.epoch != failureAttemptEpoch ||
                    _state.value.isStaleEngineSignal(engineId)
                ) {
                    return@synchronized null
                }
                if (current is TunnelState.Failed) return@synchronized current.takeIf { it.engineId == engineId }
                val failure = TunnelState.Failed(engineId, reason)
                transition(failure, markError = true)
                failure.takeIf { _state.value === it }
            }

        fun claimStop(expected: TunnelState.Failed, claim: () -> Boolean): Boolean = synchronized(lock) {
            if (_state.value !== expected || !claim()) return@synchronized false
            transition(TunnelState.Disconnecting)
            true
        }
    }

    fun activeSocksRoute(): TunnelSocksRoute? = synchronized(lock) {
        val connected = _state.value as? TunnelState.Connected ?: return@synchronized null
        if (connected.socksPort !in 1..65535 || _killswitchActive.value || _switching.value != null) {
            return@synchronized null
        }
        socksRoute ?: TunnelSocksRoute(connected.socksPort).also { socksRoute = it }
    }

    private fun invalidateSocksRoute() {
        val route = socksRoute
        socksRoute = null
        route?.invalidate()
    }

    fun onProbing(engineId: EngineId? = null) = transition(TunnelState.Probing(engineId))

    fun onConnecting(engineId: EngineId) = transition(TunnelState.Connecting(engineId))

    fun onEngineStarted(engineId: EngineId, socksPort: Int): ConnectedSession? = synchronized(lock) {
        if (_state.value.isStaleEngineSignal(engineId)) {
            PersistentLoggers.warn(TAG, "ignore stale engine started: engine=$engineId port=$socksPort")
            return@synchronized null
        }
        val previous = _connectedSession.value
        transition(TunnelState.Connected(engineId, socksPort))
        _connectedSession.value?.takeUnless { it === previous }
    }

    fun onEngineDied(engineId: EngineId, reason: String): Unit = synchronized(lock) {
        if (_state.value.isStaleEngineSignal(engineId)) {
            PersistentLoggers.warn(TAG, "ignore stale engine failure: engine=$engineId reason=$reason")
            return@synchronized
        }
        transition(TunnelState.Failed(engineId, reason), markError = true)
    }

    fun onKillswitchEngaged(engineId: EngineId, reason: String): Unit = synchronized(lock) {
        invalidateSocksRoute()
        transition(TunnelState.Failed(engineId, reason), markError = true)
        _killswitchActive.value = true
        PersistentLoggers.warn(TAG, "killswitch engaged: engine=$engineId reason=$reason")
    }

    fun onKillswitchReleased(): Unit = synchronized(lock) {
        if (_killswitchActive.compareAndSet(true, false)) {
            PersistentLoggers.info(TAG, "killswitch released")
        }
    }

    fun onDisconnecting() = transition(TunnelState.Disconnecting)

    fun onSwitchingStarted(
        from: EngineId?,
        to: EngineId?,
        autoTimeoutMs: Long? = null,
    ): Unit = synchronized(lock) {
        startSwitchingLocked(from, to, autoTimeoutMs, uiOwner = null)
    }

    fun onManualSelectionCommitted(owner: Any, target: EngineId?): Unit = synchronized(lock) {
        val pending = _switching.value
        if (pending != null && switchingUiOwner !== owner) return
        val running = when (val current = _state.value) {
            is TunnelState.Connected -> current.engineId
            is TunnelState.Connecting -> current.engineId
            is TunnelState.Probing -> current.engineId
            else -> null
        }
        if (running == null || running == target) {
            if (pending != null) {
                clearSwitchingLocked()
                PersistentLoggers.info(TAG, "switching finished: manual selection reverted")
            }
            return
        }
        startSwitchingLocked(running, target, autoTimeoutMs = null, uiOwner = owner)
    }

    private fun startSwitchingLocked(from: EngineId?, to: EngineId?, autoTimeoutMs: Long?, uiOwner: Any?) {
        invalidateSocksRoute()
        val transition = SwitchingTransition(from, to)
        val timeoutMs = if (to == null && autoTimeoutMs != null) autoTimeoutMs else switchingTimeoutFor(to)
        switchingUiOwner = uiOwner
        val generation = ++switchingGeneration
        switchingWatchdogJob?.cancel()
        switchingWatchdogJob = null
        _switching.value = transition
        PersistentLoggers.info(TAG, "switching started: $from → $to")
        if (generation != switchingGeneration) return
        switchingWatchdogJob = watchdogScope?.launch {
            delay(timeoutMs)
            synchronized(lock) {
                if (switchingGeneration == generation && _switching.value != null) {
                    switchingWatchdogJob = null
                    clearSwitchingLocked()
                    PersistentLoggers.warn(TAG, "switching watchdog cleared after ${timeoutMs}ms: $from → $to")
                }
            }
        }
    }

    private fun clearSwitchingLocked() {
        ++switchingGeneration
        switchingUiOwner = null
        switchingWatchdogJob?.cancel()
        switchingWatchdogJob = null
        _switching.value = null
    }

    fun onSwitchingFinished(reason: String): Unit = synchronized(lock) {
        if (_switching.value == null) return
        clearSwitchingLocked()
        PersistentLoggers.info(TAG, "switching finished: $reason")
    }

    fun reset() {
        synchronized(lock) {
            if (switchingUiOwner != null) clearSwitchingLocked()
            ++failureAttemptEpoch
            invalidateSocksRoute()
            _stats.value = null
            _rawStats.value = null
            _stagnant.value = false
            _killswitchActive.value = false
            sessionStartMs = 0L
            prevTxBytes = 0L
            prevRxBytes = 0L
            prevTimestampMs = 0L
            sessionBaseline = null
            smoothedBpsIn = 0.0
            smoothedBpsOut = 0.0
            stagnationMonitor.reset()
            _connectedSession.value = null
            _state.value = TunnelState.Idle
        }
    }

    @JvmOverloads
    fun updateStats(raw: TunnelStats, session: ConnectedSession? = null) {
        synchronized(lock) {
            if (session != null && _connectedSession.value !== session) return
            if (prevTimestampMs > 0L && raw.timestampMs < prevTimestampMs) {
                // A clock correction has no measurable interval. Rebase the rate, not the session totals.
                smoothedBpsIn = 0.0
                smoothedBpsOut = 0.0
            } else {
                val dtMs = (raw.timestampMs - prevTimestampMs).coerceAtLeast(1L)
                val rawBpsIn: Double = if (prevTimestampMs > 0L) {
                    ((raw.rxBytes - prevRxBytes).coerceAtLeast(0L) * 1000.0) / dtMs
                } else {
                    0.0
                }
                val rawBpsOut: Double = if (prevTimestampMs > 0L) {
                    ((raw.txBytes - prevTxBytes).coerceAtLeast(0L) * 1000.0) / dtMs
                } else {
                    0.0
                }
                smoothedBpsIn = EWMA_ALPHA * rawBpsIn + (1.0 - EWMA_ALPHA) * smoothedBpsIn
                smoothedBpsOut = EWMA_ALPHA * rawBpsOut + (1.0 - EWMA_ALPHA) * smoothedBpsOut
            }
            prevTxBytes = raw.txBytes
            prevRxBytes = raw.rxBytes
            prevTimestampMs = raw.timestampMs
            val isConnected = _state.value is TunnelState.Connected
            _rawStats.value = raw
            val normalized = if (isConnected) {
                val baseline = sessionBaseline ?: raw.also { sessionBaseline = it }
                raw.copy(
                    txPackets = (raw.txPackets - baseline.txPackets).coerceAtLeast(0L),
                    txBytes = (raw.txBytes - baseline.txBytes).coerceAtLeast(0L),
                    rxPackets = (raw.rxPackets - baseline.rxPackets).coerceAtLeast(0L),
                    rxBytes = (raw.rxBytes - baseline.rxBytes).coerceAtLeast(0L),
                )
            } else {
                raw
            }
            _stats.value = normalized.copy(
                bpsIn = smoothedBpsIn,
                bpsOut = smoothedBpsOut,
                sessionStartMs = sessionStartMs,
                sessionStartElapsedMs = _connectedSession.value?.elapsedStartMs,
            )
            val newlyStagnant = isConnected && stagnationMonitor.observe(normalized.txBytes, normalized.rxBytes)
            if (newlyStagnant != _stagnant.value) {
                _stagnant.value = newlyStagnant
                if (newlyStagnant) {
                    PersistentLoggers.warn(TAG, "stagnation detected: tx/rx flat for >= threshold")
                }
            }
        }
    }

    private fun beginConnectedSession(target: TunnelState.Connected): ConnectedSession {
        sessionStartMs = System.currentTimeMillis()
        val elapsedStartMs = SystemClock.elapsedRealtime()
        prevTxBytes = 0L
        prevRxBytes = 0L
        prevTimestampMs = 0L
        sessionBaseline = null
        smoothedBpsIn = 0.0
        smoothedBpsOut = 0.0
        stagnationMonitor.reset()
        _stagnant.value = false
        _stats.value = null
        _rawStats.value = null
        return ConnectedSession(target.engineId, target.socksPort, elapsedStartMs)
    }

    private fun transition(target: TunnelState, markError: Boolean = false) {
        synchronized(lock) {
            val current = _state.value
            if (current == target) return
            if (!isTunnelTransitionAllowed(current, target)) {
                PersistentLoggers.warn(
                    TAG,
                    "invalid transition ${name(current)} → ${name(target)} ignored",
                )
                return
            }
            if (target is TunnelState.Probing) ++failureAttemptEpoch
            if (markError) {
                PersistentLoggers.error(TAG, "${name(current)} → ${name(target)}")
            } else {
                PersistentLoggers.info(TAG, "${name(current)} → ${name(target)}")
            }
            invalidateSocksRoute()
            _connectedSession.value = (target as? TunnelState.Connected)?.let(::beginConnectedSession)
            _state.value = target
            val sw = _switching.value
            if (sw != null) {
                val terminal = when (target) {
                    is TunnelState.Connected -> sw.to == null || sw.to == target.engineId
                    is TunnelState.Failed -> true
                    else -> false
                }
                if (terminal) {
                    clearSwitchingLocked()
                    PersistentLoggers.info(TAG, "switching cleared on transition → ${name(target)}")
                }
            }
        }
    }

    private fun switchingTimeoutFor(target: EngineId?): Long = when {
        switchingTimeoutMs != SWITCHING_TIMEOUT_MS -> switchingTimeoutMs
        target == EngineId.FPTN -> FPTN_SWITCHING_TIMEOUT_MS
        else -> EngineStartupBudget.switchingTimeoutMs(target) ?: switchingTimeoutMs
    }

    internal companion object {
        const val TAG = "TunnelController"
        const val EWMA_ALPHA = 0.4
        const val SWITCHING_TIMEOUT_MS = 12_000L
        const val FPTN_SWITCHING_TIMEOUT_MS = 25_000L
    }
}

private fun TunnelState.isStaleEngineSignal(engineId: EngineId): Boolean = when (this) {
    is TunnelState.Probing -> this.engineId != null && this.engineId != engineId
    is TunnelState.Connecting -> this.engineId != engineId
    is TunnelState.Connected -> this.engineId != engineId
    is TunnelState.Disconnecting -> true
    else -> false
}

internal fun isTunnelTransitionAllowed(from: TunnelState, to: TunnelState): Boolean = when (from) {
    is TunnelState.Idle -> to is TunnelState.Probing
    is TunnelState.Probing ->
        to is TunnelState.Connecting ||
            to is TunnelState.Failed ||
            to is TunnelState.Disconnecting
    is TunnelState.Connecting ->
        to is TunnelState.Connected ||
            to is TunnelState.Failed ||
            to is TunnelState.Disconnecting
    is TunnelState.Connected ->
        to is TunnelState.Disconnecting ||
            to is TunnelState.Failed
    is TunnelState.Disconnecting ->
        to is TunnelState.Idle ||
            to is TunnelState.Failed
    is TunnelState.Failed ->
        to is TunnelState.Probing ||
            to is TunnelState.Idle ||
            to is TunnelState.Disconnecting
}

private fun name(s: TunnelState): String = when (s) {
    is TunnelState.Idle -> "Idle"
    is TunnelState.Probing -> "Probing"
    is TunnelState.Connecting -> "Connecting(${s.engineId})"
    is TunnelState.Connected -> "Connected(${s.engineId}, port=${s.socksPort})"
    is TunnelState.Failed -> "Failed(${s.engineId}, ${s.reason})"
    is TunnelState.Disconnecting -> "Disconnecting"
}
