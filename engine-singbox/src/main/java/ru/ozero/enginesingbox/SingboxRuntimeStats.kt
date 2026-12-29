package ru.ozero.enginesingbox

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import ru.ozero.enginescore.EngineStats

internal fun singboxRuntimeStats(
    process: () -> ISingboxEngineProcess?,
    onFailure: (Throwable) -> Unit,
    pollIntervalMs: Long,
): Flow<EngineStats> = flow {
    while (true) {
        val p = process()
        if (p != null) {
            val s = runCatching { p.stats }.onFailure(onFailure).getOrNull()
            if (s?.available == true) {
                emit(
                    EngineStats(
                        bytesIn = s.rxTotal,
                        bytesOut = s.txTotal,
                        activeConnections = s.activeConnections,
                    ),
                )
            }
        }
        delay(pollIntervalMs)
    }
}
