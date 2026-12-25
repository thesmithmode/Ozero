package ru.ozero.desktop.engines.byedpi

import java.net.Inet4Address
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.DesktopVpnRoutes
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProbeWorker
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.enginesingbox.RoutedProbeCancellation

internal data class DesktopByeDpiStrategyResult(
    val candidate: DesktopByeDpiStrategyCandidate,
    val sites: List<DesktopByeDpiSiteResult> = emptyList(),
    val startFailed: Boolean = false,
) {
    val successfulSites: Int get() = sites.count(DesktopByeDpiSiteResult::successful)
    val meanLatencyMillis: Long? get() = sites.filter(DesktopByeDpiSiteResult::successful)
        .map(DesktopByeDpiSiteResult::elapsedMillis).takeIf(List<Long>::isNotEmpty)?.average()?.toLong()
}

internal val desktopByeDpiStrategyRank = compareByDescending<DesktopByeDpiStrategyResult> { it.successfulSites }
    .thenBy { it.meanLatencyMillis ?: Long.MAX_VALUE }

internal data class DesktopByeDpiScanRuntime(val engine: DesktopProxyEngine, val owner: AutoCloseable)

internal class ByeDpiStrategyScanUnavailable(val reason: Reason) : IllegalStateException(reason.name) {
    enum class Reason { FOREIGN_OR_UNKNOWN_VPN, NO_RESOLVED_SITES }
}

/** One explicit offline-VPN scan, one native listener at a time, no system routing changes. */
internal class DesktopByeDpiStrategyScan(
    private val openRuntime: () -> DesktopByeDpiScanRuntime = {
        BundledByeDpiRuntime().let { DesktopByeDpiScanRuntime(it, it) }
    },
    private val resolve: (String) -> Inet4Address? = ::resolveByeDpiProbeAddress,
    private val idleNetwork: () -> Boolean = { DesktopVpnRoutes.preflightSnapshot()?.isEmpty() == true },
    private val cancelPendingNativeStart: () -> Unit = {
        LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("byedpi"))
    },
    private val probe: (
        String, Inet4Address?, Int, Int, RoutedProbeCancellation,
        java.util.concurrent.ScheduledExecutorService
    ) -> DesktopByeDpiSiteResult =
        { host, address, port, timeout, cancellation, deadlines ->
            DesktopByeDpiSiteProbe(deadlines).check(host, address, port, timeout, cancellation)
        },
) {
    private val active = AtomicReference<Run?>()
    private val closing = AtomicBoolean(false)
    val busy: Boolean get() = active.get() != null

    fun run(
        candidates: List<DesktopByeDpiStrategyCandidate>,
        hosts: List<String>,
        timeoutSeconds: Int,
        onResult: (DesktopByeDpiStrategyResult) -> Unit,
    ) {
        require(candidates.isNotEmpty() && candidates.size <= MAX_STRATEGIES)
        require(hosts.isNotEmpty() && hosts.size <= MAX_HOSTS && hosts.all(ByeDpiDesktopArguments::isDomain))
        require(timeoutSeconds in 1..10)
        val scan = Run(Thread.currentThread())
        if (closing.get() || !active.compareAndSet(null, scan)) {
            scan.workers.shutdownNow()
            scan.deadlines.shutdownNow()
            error("The ByeDPI strategy scan is already running or the application is closing.")
        }
        try {
            check(!closing.get())
            performScan(scan, candidates, hosts, timeoutSeconds, onResult)
        } finally {
            scan.worker.detach()
            scan.cancellation.cancel()
            val interrupted = Thread.interrupted()
            try {
                check(cleanup(scan)) { "Не удалось остановить тестовый ByeDPI. Повторите остановку." }
            } finally {
                scan.finished.countDown()
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }

    private fun performScan(
        scan: Run,
        candidates: List<DesktopByeDpiStrategyCandidate>,
        hosts: List<String>,
        timeoutSeconds: Int,
        onResult: (DesktopByeDpiStrategyResult) -> Unit,
    ) {
        requireIdleNetwork()
        val addresses = if (candidates.any { it.arguments != null }) {
            resolveSites(scan, hosts.distinct())
        } else {
            emptyList()
        }
        if (addresses.isNotEmpty() && addresses.none { it.second != null } && !scan.cancellation.isCancelled()) {
            throw ByeDpiStrategyScanUnavailable(ByeDpiStrategyScanUnavailable.Reason.NO_RESOLVED_SITES)
        }
        for (candidate in candidates) {
            if (scan.cancellation.isCancelled() || Thread.currentThread().isInterrupted) break
            if (candidate.arguments != null) requireIdleNetwork()
            val result = measure(scan, candidate, addresses, timeoutSeconds * 1_000)
            if (!scan.cancellation.isCancelled()) {
                if (candidate.arguments != null) requireIdleNetwork()
                onResult(result)
            }
        }
    }

    private fun requireIdleNetwork() {
        if (!idleNetwork()) {
            throw ByeDpiStrategyScanUnavailable(ByeDpiStrategyScanUnavailable.Reason.FOREIGN_OR_UNKNOWN_VPN)
        }
    }

    private fun resolveSites(scan: Run, hosts: List<String>): List<Pair<String, Inet4Address?>> =
        scan.workers.invokeAll(
            hosts.map { host ->
                Callable {
                    host to if (scan.cancellation.isCancelled()) null else runCatching { resolve(host) }.getOrNull()
                }
            }
        ).map { it.get() }

    private fun measure(
        scan: Run,
        candidate: DesktopByeDpiStrategyCandidate,
        addresses: List<Pair<String, Inet4Address?>>,
        timeoutMillis: Int,
    ): DesktopByeDpiStrategyResult {
        val args = candidate.arguments ?: return DesktopByeDpiStrategyResult(candidate)
        if (addresses.none { it.second != null }) {
            return DesktopByeDpiStrategyResult(
                candidate,
                addresses.map {
                    DesktopByeDpiSiteResult(it.first, 0, failure = DesktopByeDpiProbeFailure.DNS)
                }
            )
        }
        val runtime = scan.runtime ?: openRuntime().also { scan.runtime = it }
        val session = try {
            launchCandidate(scan, runtime, args) ?: return DesktopByeDpiStrategyResult(candidate)
        } catch (failure: Exception) {
            retireFailedRuntime(scan, runtime, failure)
            return DesktopByeDpiStrategyResult(candidate, startFailed = true)
        }
        return try {
            measureSession(scan, candidate, addresses, timeoutMillis, session)
        } finally {
            scan.worker.cleanup { session.close() }
        }
    }

    private fun launchCandidate(scan: Run, runtime: DesktopByeDpiScanRuntime, args: String): ProxyEngineSession? {
        if (Thread.currentThread().isInterrupted || !scan.worker.beginNativeStart()) return null
        return try {
            runtime.engine.start(DesktopByeDpiSettings(args = args).runtimeConfig())
        } finally {
            scan.worker.endNativeStart()
        }
    }

    private fun retireFailedRuntime(scan: Run, runtime: DesktopByeDpiScanRuntime, failure: Exception) {
        // Failed native startup may still own a privileged lease. Do not admit
        // another candidate before the exact runtime is confirmed stopped.
        scan.worker.cleanup {
            try {
                runtime.owner.close()
                scan.runtime = null
            } catch (cleanup: Exception) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
                throw failure
            }
        }
    }

    private fun measureSession(
        scan: Run,
        candidate: DesktopByeDpiStrategyCandidate,
        addresses: List<Pair<String, Inet4Address?>>,
        timeoutMillis: Int,
        session: ProxyEngineSession,
    ): DesktopByeDpiStrategyResult {
        check(session.host == "127.0.0.1" && session.socksCredentials == null && session.isAlive()) {
            "Unexpected native SOCKS endpoint"
        }
        val results = scan.workers.invokeAll(
            addresses.map { (host, address) ->
                Callable {
                    if (scan.cancellation.isCancelled()) {
                        DesktopByeDpiSiteResult(host, 0)
                    } else {
                        probe(host, address, session.port, timeoutMillis, scan.cancellation, scan.deadlines)
                    }
                }
            }
        ).map { it.get() }
        return if (session.isAlive()) {
            DesktopByeDpiStrategyResult(candidate, results)
        } else {
            DesktopByeDpiStrategyResult(candidate, startFailed = true)
        }
    }

    /** True when the owned scan received cancellation. Do not interrupt its cleanup again. */
    fun cancel(): Boolean {
        val scan = active.get() ?: return false
        scan.requestCancel(cancelPendingNativeStart)
        return true
    }

    fun retryCleanup(): Boolean {
        val scan = active.get() ?: return true
        return scan.finished.count == 0L && cleanup(scan)
    }

    fun stopAndClose(): Boolean {
        closing.set(true)
        val scan = active.get() ?: return true
        scan.requestCancel(cancelPendingNativeStart)
        return scan.finished.await(8, TimeUnit.SECONDS) && cleanup(scan)
    }

    private fun cleanup(scan: Run): Boolean = synchronized(scan) {
        if (active.get() !== scan) return@synchronized true
        scan.workers.shutdownNow()
        scan.deadlines.shutdownNow()
        val runtimeClosed = runCatching { scan.runtime?.owner?.close() }.isSuccess
        if (runtimeClosed) scan.runtime = null
        val workersStopped = scan.workers.awaitTermination(5, TimeUnit.SECONDS)
        val deadlinesStopped = scan.deadlines.awaitTermination(5, TimeUnit.SECONDS)
        val complete = runtimeClosed && workersStopped && deadlinesStopped
        if (complete) active.compareAndSet(scan, null)
        complete
    }

    private class Run(thread: Thread) {
        val cancellation = RoutedProbeCancellation()
        val workers = Executors.newFixedThreadPool(PARALLELISM)
        val deadlines = Executors.newSingleThreadScheduledExecutor()
        val finished = CountDownLatch(1)
        val worker = DesktopProbeWorker(thread)
        var runtime: DesktopByeDpiScanRuntime? = null

        fun requestCancel(cancelNative: () -> Unit) {
            cancellation.cancel()
            if (worker.requestCancellation()) runCatching(cancelNative)
        }
    }

    companion object {
        const val MAX_STRATEGIES = 128
        const val MAX_HOSTS = 64
        private const val PARALLELISM = 8
    }
}
