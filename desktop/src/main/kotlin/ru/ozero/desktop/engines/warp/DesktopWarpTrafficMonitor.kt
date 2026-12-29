package ru.ozero.desktop.engines.warp

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Owns sampling and discards results from sessions that are no longer current. */
internal class DesktopWarpTrafficMonitor(
    private val lock: Any,
    private val sampler: DesktopWarpTrafficSampler,
    private val executor: ScheduledExecutorService,
    private val isCurrent: (Long) -> Boolean,
    private val publish: () -> Unit,
) {
    private var trafficTask: ScheduledFuture<*>? = null

    @Volatile
    var sample: DesktopWarpTrafficSample? = null
        private set

    fun start(interfaceName: String, generation: Long) {
        synchronized(lock) {
            trafficTask?.cancel(true)
            sample = null
            trafficTask = executor.scheduleAtFixedRate(
                {
                    val next = sampler.sample(interfaceName)
                    if (next != null) {
                        synchronized(lock) {
                            if (isCurrent(generation) && next != sample) {
                                sample = next
                                publish()
                            }
                        }
                    }
                },
                0,
                TRAFFIC_SAMPLE_INTERVAL_SECONDS,
                TimeUnit.SECONDS,
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            trafficTask?.cancel(true)
            trafficTask = null
            sample = null
        }
    }

    private companion object {
        const val TRAFFIC_SAMPLE_INTERVAL_SECONDS = 1L
    }
}
