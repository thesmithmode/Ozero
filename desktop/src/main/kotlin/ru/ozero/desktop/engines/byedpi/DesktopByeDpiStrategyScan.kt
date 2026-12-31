package ru.ozero.desktop.engines.byedpi

import java.net.Inet4Address
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.DesktopVpnRoutes
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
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
    private val active = AtomicReference<DesktopStrategyScanRun?>()
    private val closing = AtomicBoolean(false)
    val busy: Boolean get() = active.get() != null

    fun run(
        candidates: List<DesktopByeDpiStrategyCandidate>,
        hosts: List<String>,
        timeoutSeconds: Int,
        onResult: (DesktopByeDpiStrategyResult) -> Unit,
    ) {
        require(timeoutSeconds in 1..15)
        val options = StrategyTestSettings(
            evolutionMode = false, concurrentLimit = PARALLELISM, timeoutSeconds = timeoutSeconds, delayBetweenMs = 0,
        )
        quick(candidates, hosts, options, onResult)
    }

    fun quick(
        candidates: List<DesktopByeDpiStrategyCandidate>,
        hosts: List<String>,
        options: StrategyTestSettings,
        onResult: (DesktopByeDpiStrategyResult) -> Unit,
    ): Boolean {
        require(candidates.isNotEmpty() && candidates.size <= MAX_STRATEGIES)
        return withScan(hosts, options, candidates.any { it.arguments != null }) { scan, addresses ->
            candidates.forEachIndexed { index, candidate ->
                if (scan.cancelled()) return@withScan
                if (index > 0 && options.delayBetweenMs > 0) Thread.sleep(options.delayBetweenMs)
                val result = measure(scan, candidate, addresses)
                if (!scan.cancelled()) onResult(result)
            }
        }
    }

    fun evolve(
        seeds: List<String>,
        hosts: List<String>,
        options: StrategyTestSettings,
        onProgress: (DesktopEvolutionProgress) -> Unit,
    ): DesktopEvolutionProgress? {
        var result: DesktopEvolutionProgress? = null
        val complete = withScan(hosts, options, true) { scan, addresses ->
            val engine = DesktopEvolutionEngine(scan::cancelled) { candidate -> openTrial(scan, candidate, addresses) }
            result = evolveStrategies(engine, seeds, addresses.map { it.first }, options, onProgress)
        }
        return result.takeIf { complete }
    }

    private fun withScan(
        hosts: List<String>,
        options: StrategyTestSettings,
        resolveHosts: Boolean,
        action: (DesktopStrategyScanRun, List<Pair<String, Inet4Address?>>) -> Unit,
    ): Boolean {
        require(hosts.isNotEmpty() && hosts.size <= MAX_HOSTS && hosts.all(ByeDpiDesktopArguments::isDomain))
        require(options == options.normalized())
        val scan = DesktopStrategyScanRun(Thread.currentThread(), options)
        if (closing.get() || !active.compareAndSet(null, scan)) {
            scan.release()
            error("The ByeDPI strategy scan is already running or the application is closing.")
        }
        try {
            check(!closing.get())
            requireIdleNetwork()
            val addresses = if (resolveHosts) resolveSites(scan, hosts.distinct()) else emptyList()
            if (resolveHosts && addresses.none { it.second != null } && !scan.cancelled()) {
                throw ByeDpiStrategyScanUnavailable(ByeDpiStrategyScanUnavailable.Reason.NO_RESOLVED_SITES)
            }
            if (!scan.cancelled()) action(scan, addresses)
            return !scan.cancelled()
        } catch (interrupted: InterruptedException) {
            if (!scan.cancellation.isCancelled()) throw interrupted
            return false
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

    private fun requireIdleNetwork() {
        if (!idleNetwork()) {
            throw ByeDpiStrategyScanUnavailable(ByeDpiStrategyScanUnavailable.Reason.FOREIGN_OR_UNKNOWN_VPN)
        }
    }

    private fun resolveSites(scan: DesktopStrategyScanRun, hosts: List<String>): List<Pair<String, Inet4Address?>> =
        scan.workers.invokeAll(
            hosts.map { host ->
                Callable {
                    host to if (scan.cancellation.isCancelled()) null else runCatching { resolve(host) }.getOrNull()
                }
            }
        ).map { it.get() }

    private fun measure(
        scan: DesktopStrategyScanRun,
        candidate: DesktopByeDpiStrategyCandidate,
        addresses: List<Pair<String, Inet4Address?>>,
    ): DesktopByeDpiStrategyResult {
        if (candidate.arguments == null) return DesktopByeDpiStrategyResult(candidate)
        val trial = openTrial(scan, candidate, addresses)
            ?: return DesktopByeDpiStrategyResult(candidate, startFailed = true)
        return trial.use { it.measure() }
    }

    private fun openTrial(
        scan: DesktopStrategyScanRun,
        candidate: DesktopByeDpiStrategyCandidate,
        addresses: List<Pair<String, Inet4Address?>>,
    ): DesktopStrategyTrial? {
        val args = candidate.arguments ?: return null
        requireIdleNetwork()
        val runtime = scan.runtime ?: openRuntime().also { scan.runtime = it }
        val session = try {
            launchCandidate(scan, runtime, args) ?: return null
        } catch (failure: Exception) {
            retireFailedRuntime(scan, runtime, failure)
            if (!scan.cancelled()) requireIdleNetwork()
            return null
        }
        return DesktopStrategyTrial(
            port = session.port,
            measure = { measureSession(scan, candidate, addresses, session) },
            release = {
                scan.worker.cleanup { session.close() }
                if (!scan.cancelled()) requireIdleNetwork()
            },
        )
    }

    private fun launchCandidate(
        scan: DesktopStrategyScanRun,
        runtime: DesktopByeDpiScanRuntime,
        args: String,
    ): ProxyEngineSession? {
        if (Thread.currentThread().isInterrupted || !scan.worker.beginNativeStart()) return null
        return try {
            runtime.engine.start(DesktopByeDpiSettings(args = args).runtimeConfig())
        } finally {
            scan.worker.endNativeStart()
        }
    }

    private fun retireFailedRuntime(
        scan: DesktopStrategyScanRun,
        runtime: DesktopByeDpiScanRuntime,
        failure: Exception,
    ) {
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
        scan: DesktopStrategyScanRun,
        candidate: DesktopByeDpiStrategyCandidate,
        addresses: List<Pair<String, Inet4Address?>>,
        session: ProxyEngineSession,
    ): DesktopByeDpiStrategyResult {
        check(session.host == "127.0.0.1" && session.socksCredentials == null && session.isAlive()) {
            "Unexpected native SOCKS endpoint"
        }
        val results = scan.workers.invokeAll(
            addresses.map { (host, address) ->
                Callable { measureSite(scan, host, address, session.port) }
            }
        ).map { it.get() }
        return if (session.isAlive()) {
            DesktopByeDpiStrategyResult(candidate, results)
        } else {
            DesktopByeDpiStrategyResult(candidate, startFailed = true)
        }
    }

    private fun measureSite(
        scan: DesktopStrategyScanRun,
        host: String,
        address: Inet4Address?,
        port: Int,
    ): DesktopByeDpiSiteResult {
        val attempts = if (scan.options.evolutionMode) 1 else scan.options.requestsPerDomain
        var result = DesktopByeDpiSiteResult(host, 0)
        repeat(attempts) {
            if (scan.cancellation.isCancelled()) return result
            result = probe(host, address, port, scan.options.timeoutSeconds * 1_000, scan.cancellation, scan.deadlines)
            if (result.successful) return result
        }
        return result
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

    private fun cleanup(scan: DesktopStrategyScanRun): Boolean = synchronized(scan) {
        if (active.get() !== scan) return@synchronized true
        val complete = scan.release()
        if (complete) active.compareAndSet(scan, null)
        complete
    }

    companion object {
        const val MAX_STRATEGIES = 128
        const val MAX_HOSTS = 64
        private const val PARALLELISM = 8
    }
}
