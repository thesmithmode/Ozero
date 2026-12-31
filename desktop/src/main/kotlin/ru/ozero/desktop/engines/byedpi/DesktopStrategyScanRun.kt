package ru.ozero.desktop.engines.byedpi

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.desktop.vpn.core.DesktopProbeWorker
import ru.ozero.enginesingbox.RoutedProbeCancellation

internal class DesktopStrategyScanRun(thread: Thread, val options: StrategyTestSettings) {
    fun cancelled() = cancellation.isCancelled() || Thread.currentThread().isInterrupted

    val cancellation = RoutedProbeCancellation()
    val workers = Executors.newFixedThreadPool(options.concurrentLimit)
    val deadlines = Executors.newSingleThreadScheduledExecutor()
    val finished = CountDownLatch(1)
    val worker = DesktopProbeWorker(thread)
    var runtime: DesktopByeDpiScanRuntime? = null

    fun requestCancel(cancelNative: () -> Unit) {
        cancellation.cancel()
        if (worker.requestCancellation()) runCatching(cancelNative)
    }

    fun release(): Boolean {
        workers.shutdownNow()
        deadlines.shutdownNow()
        val runtimeClosed = runCatching { runtime?.owner?.close() }.isSuccess
        if (runtimeClosed) runtime = null
        val workersStopped = workers.awaitTermination(5, TimeUnit.SECONDS)
        val deadlinesStopped = deadlines.awaitTermination(5, TimeUnit.SECONDS)
        return runtimeClosed && workersStopped && deadlinesStopped
    }
}
