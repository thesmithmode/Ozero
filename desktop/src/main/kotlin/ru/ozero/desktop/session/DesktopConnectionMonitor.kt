package ru.ozero.desktop.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal data class DesktopConnectionTick(
    val snapshots: DesktopEngineSnapshots,
    val transition: DesktopConnectionTransition,
    val traffic: DesktopTrafficHistoryUpdate,
)

/** Samples engine controllers off the UI thread and publishes one consistent snapshot per tick. */
internal class DesktopConnectionMonitor(
    private val read: () -> DesktopEngineSnapshots,
    private val traffic: DesktopTrafficHistoryTracker,
    private val intervalMillis: Long = POLL_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val singboxState: StateFlow<SingboxDesktopConnection.VersionedSnapshot>? = null,
    private val fptnState: StateFlow<FptnDesktopConnection.VersionedSnapshot>? = null,
    private val warpState: StateFlow<DesktopWarpConnection.VersionedSnapshot>? = null,
    private val elapsedClock: (() -> Long)? = null,
) {
    private val current = MutableStateFlow(read())
    private val tickMutex = Mutex()
    private var lastTransitionSnapshot = current.value
    val snapshots: StateFlow<DesktopEngineSnapshots> = current.asStateFlow()

    suspend fun collectSingboxState() {
        val source = singboxState ?: return
        source.collect {
            current.update { it.copy(singbox = source.value.snapshot) }
        }
    }

    suspend fun collectFptnState() {
        val source = fptnState ?: return
        source.collect { current.update { it.copy(fptn = source.value.snapshot) } }
    }

    suspend fun collectWarpState() {
        val source = warpState ?: return
        source.collect { current.update { it.copy(warp = source.value.snapshot) } }
    }

    suspend fun tick(): DesktopConnectionTick = tickMutex.withLock {
        val next = withContext(io) { read() }
        // The controllers may have published while read() was running, before their observer
        // coroutines are scheduled. Do not report the old aggregate as a fresh tick.
        val merged = current.updateAndGet {
            next.copy(
                singbox = singboxState?.value?.snapshot ?: next.singbox,
                fptn = fptnState?.value?.snapshot ?: next.fptn,
                warp = warpState?.value?.snapshot ?: next.warp,
            )
        }
        val update = withContext(io) { traffic.observe(merged, clock(), elapsedClock?.invoke()) }
        val transition = desktopConnectionTransition(lastTransitionSnapshot, merged)
        lastTransitionSnapshot = merged
        DesktopConnectionTick(merged, transition, update)
    }

    suspend fun run(onTick: suspend (DesktopConnectionTick) -> Unit) {
        while (currentCoroutineContext().isActive) {
            onTick(tick())
            delay(intervalMillis)
        }
    }

    companion object {
        const val POLL_INTERVAL_MS = 250L
    }
}
