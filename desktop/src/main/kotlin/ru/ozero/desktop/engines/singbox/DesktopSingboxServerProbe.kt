package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.vpn.core.DesktopProbeWorker

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.engines.warp.WarpSocksSocketFactory
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.enginesingbox.RoutedProbeCancellation
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.singboxconfig.ConfigBuilder

internal data class DesktopServerProbeResult(
    val latencyMs: Long? = null,
    val reason: RoutedProbeResult.Reason? = null,
    val unsupported: Boolean = false,
) {
    val isSuccessful: Boolean get() = latencyMs != null

    companion object {
        fun from(result: RoutedProbeResult): DesktopServerProbeResult = when (result) {
            is RoutedProbeResult.Success -> DesktopServerProbeResult(latencyMs = result.latencyMs)
            is RoutedProbeResult.Failure -> DesktopServerProbeResult(reason = result.reason)
        }
    }
}

internal data class DesktopProbeCandidate(val profileId: String, val outbound: JSONObject)

internal fun planDesktopServerProbes(
    profiles: List<DesktopSubscriptionProfile>,
    ipv6Enabled: Boolean,
): Pair<List<DesktopProbeCandidate>, Map<String, DesktopServerProbeResult>> {
    val rejected = LinkedHashMap<String, DesktopServerProbeResult>()
    val candidates = profiles.distinctBy(DesktopSubscriptionProfile::id).mapNotNull { profile ->
        runCatching { DesktopProbeCandidate(profile.id, cachedAutomaticOutbound(profile, ipv6Enabled)) }
            .getOrElse {
                rejected[profile.id] = DesktopServerProbeResult(unsupported = true)
                null
            }
    }
    return candidates to rejected
}

internal fun desktopServerProbeConfig(
    candidates: List<DesktopProbeCandidate>,
    ports: List<Int>,
    ipv6Enabled: Boolean,
    credentials: SocksCredentials,
): String = ConfigBuilder.buildCachedProbeConfig(
    candidates.mapIndexed { index, candidate ->
        JSONObject(candidate.outbound.toString()).put("tag", "probe-out-$index").toString()
    },
    ports,
    ipv6Enabled,
    credentials.username,
    credentials.password,
)

/**
 * Probing intentionally connects to the selected proxy from an idle desktop session.
 * It has no TUN, policy leases or system proxy setting. Each SOCKS inbound maps to
 * precisely one cached proxy, and the Android HTTPS/204 probe measures actual egress.
 */
internal class DesktopSingboxServerProbe(
    private val extract: () -> BundledSingboxRuntime = BundledSingboxRuntime::extract,
    private val createProcess: (BundledSingboxRuntime) -> DesktopSingboxProcess =
        { runtime -> DesktopSingboxProcess(runtime.executable) },
    private val probe: (Int, Int, SocksCredentials, RoutedProbeCancellation) -> DesktopServerProbeResult =
        { port, timeoutMs, credentials, cancellation ->
            val client = SingboxHttp204RoutedProbe(
                timeoutMs = timeoutMs,
                routedSocket = { _, socksPort ->
                    WarpSocksSocketFactory(
                        socksPort, credentials.username, credentials.password, timeoutMs,
                    ).createSocket()
                },
            )
            DesktopServerProbeResult.from(
                client.probeUntil(
                    port,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong()),
                    cancellation,
                )
            )
        },
) {
    private val closing = AtomicBoolean()
    private val active = AtomicReference<Scan?>()
    val busy: Boolean get() = active.get() != null

    /** True when the owned scan received cancellation. Do not interrupt its cleanup again. */
    fun cancel(): Boolean {
        val scan = active.get() ?: return false
        scan.requestCancel()
        return true
    }

    fun run(
        profiles: List<DesktopSubscriptionProfile>,
        ipv6Enabled: Boolean,
        timeoutSeconds: Int,
        onResults: (Map<String, DesktopServerProbeResult>) -> Unit,
    ): Boolean {
        require(timeoutSeconds in 1..10)
        val scan = Scan(Thread.currentThread())
        check(!closing.get() && active.compareAndSet(null, scan)) { "Проверка уже запущена." }
        try {
            check(!closing.get()) { "Приложение закрывается." }
            val (candidates, rejected) = planDesktopServerProbes(profiles, ipv6Enabled)
            if (rejected.isNotEmpty()) onResults(rejected)
            if (candidates.isEmpty() || scan.cancellation.isCancelled()) return false
            val runtime = extract().also { scan.runtime = it }
            if (scan.cancellation.isCancelled()) return false
            val process = createProcess(runtime).also { scan.process = it }
            val credentials = SocksCredentials(UUID.randomUUID().toString(), UUID.randomUUID().toString())
            val batchRunner = BatchRunner(scan, process, runtime, ipv6Enabled, timeoutSeconds * 1_000, credentials)
            for (batch in candidates.chunked(BATCH_SIZE)) {
                if (scan.cancellation.isCancelled()) break
                batchRunner.run(batch, onResults)
            }
        } finally {
            scan.worker.detach()
            scan.cancelSockets()
            // runInterruptible may have interrupted this thread. Always attempt owned cleanup.
            val interrupted = Thread.interrupted()
            try {
                check(cleanup(scan)) { "Не удалось остановить тестовый sing-box. Повторите остановку." }
            } finally {
                scan.finished.countDown()
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        return !scan.cancelRequested
    }

    /** Called from the shutdown worker, or by an explicit retry after failed cleanup. */
    fun stopAndClose(): Boolean {
        closing.set(true)
        val scan = active.get() ?: return true
        scan.requestCancel()
        return scan.finished.await(8, TimeUnit.SECONDS) && cleanup(scan)
    }

    fun retryCleanup(): Boolean {
        val scan = active.get() ?: return true
        return scan.finished.count == 0L && cleanup(scan)
    }

    private fun cleanup(scan: Scan): Boolean = synchronized(scan) {
        if (active.get() !== scan) return@synchronized true
        if (scan.process?.stop()?.let { it !is DesktopSingboxProcess.State.Stopped } == true) {
            return@synchronized false
        }
        scan.process = null
        val closed = runCatching { scan.runtime?.close() }.isSuccess
        if (closed) {
            scan.runtime = null
            active.compareAndSet(scan, null)
        }
        closed
    }

    private class Scan(worker: Thread) {
        @Volatile var cancelRequested = false
        val cancellation = RoutedProbeCancellation()
        val finished = CountDownLatch(1)
        val worker = DesktopProbeWorker(worker)
        var runtime: BundledSingboxRuntime? = null
        var process: DesktopSingboxProcess? = null
        private val probeSockets = ConcurrentHashMap.newKeySet<RoutedProbeCancellation>()

        fun cancelSockets() {
            cancellation.cancel()
            probeSockets.forEach(RoutedProbeCancellation::cancel)
        }

        fun requestCancel() {
            cancelRequested = true
            cancelSockets()
            worker.requestCancellation()
        }

        fun registerProbe(): RoutedProbeCancellation {
            val token = RoutedProbeCancellation()
            probeSockets.add(token)
            if (cancellation.isCancelled()) token.cancel()
            return token
        }

        fun releaseProbe(token: RoutedProbeCancellation) {
            token.cancel()
            probeSockets.remove(token)
        }
    }

    private inner class BatchRunner(
        private val scan: Scan,
        private val process: DesktopSingboxProcess,
        private val runtime: BundledSingboxRuntime,
        private val ipv6Enabled: Boolean,
        private val timeoutMs: Int,
        private val credentials: SocksCredentials,
    ) {
        fun run(
            candidates: List<DesktopProbeCandidate>,
            onResults: (Map<String, DesktopServerProbeResult>) -> Unit,
            portRetriesRemaining: Int = PORT_RACE_RETRIES,
        ) {
            if (scan.cancellation.isCancelled()) return
            val ports = allocateProbePorts(candidates.size)
            val config = try {
                desktopServerProbeConfig(candidates, ports, ipv6Enabled, credentials)
            } catch (_: IllegalArgumentException) {
                retrySmaller(candidates, onResults)
                return
            }
            val localBindCollision = AtomicBoolean(false)
            val state = process.start(
                config,
                runtime.runtimeDirectory,
                { ports.all(::isProbePortReady) },
            ) { line ->
                if (isProbePortBindCollision(line, ports)) localBindCollision.set(true)
            }
            if (state !is DesktopSingboxProcess.State.ProcessRunning) {
                scan.worker.cleanup { check(process.stop() is DesktopSingboxProcess.State.Stopped) }
                if (scan.cancellation.isCancelled()) return
                if (state is DesktopSingboxProcess.State.Failed &&
                    state.message.startsWith("sing-box config rejected")
                ) {
                    retrySmaller(candidates, onResults)
                    return
                }
                if (localBindCollision.get() && portRetriesRemaining > 0) {
                    run(candidates, onResults, portRetriesRemaining - 1)
                    return
                }
                error("Не удалось запустить проверку серверов sing-box.")
            }
            val workers = Executors.newFixedThreadPool(minOf(PARALLELISM, candidates.size))
            val deadlines = Executors.newSingleThreadScheduledExecutor()
            var completed = false
            try {
                val results = performProbes(workers, deadlines, candidates, ports)
                completed = true
                if (!scan.cancellation.isCancelled()) {
                    check(process.runningExitSignal() != null) { "Тестовый sing-box завершился во время проверки." }
                    onResults(results)
                }
            } finally {
                if (!completed) scan.cancelSockets()
                deadlines.shutdownNow()
                scan.worker.cleanup {
                    shutdownProbeWorkers(workers)
                    check(process.stop() is DesktopSingboxProcess.State.Stopped)
                }
            }
        }

        private fun retrySmaller(
            candidates: List<DesktopProbeCandidate>,
            onResults: (Map<String, DesktopServerProbeResult>) -> Unit,
        ) {
            if (candidates.size == 1) {
                onResults(mapOf(candidates.single().profileId to DesktopServerProbeResult(unsupported = true)))
            } else {
                candidates.chunked((candidates.size + 1) / 2).forEach { run(it, onResults) }
            }
        }

        private fun performProbes(
            workers: ExecutorService,
            deadlines: ScheduledExecutorService,
            candidates: List<DesktopProbeCandidate>,
            ports: List<Int>,
        ): Map<String, DesktopServerProbeResult> = workers.invokeAll(
            candidates.zip(ports).map { (candidate, port) ->
                Callable { candidate.profileId to measureWithDeadline(deadlines, port) }
            },
        ).associate { it.get() }

        private fun measureWithDeadline(deadlines: ScheduledExecutorService, port: Int): DesktopServerProbeResult {
            val token = scan.registerProbe()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
            val alarm = deadlines.schedule(token::cancel, timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            return try {
                val measured = probe(port, timeoutMs, credentials, token)
                if (System.nanoTime() >= deadline) {
                    DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT)
                } else {
                    measured
                }
            } finally {
                alarm.cancel(false)
                scan.releaseProbe(token)
            }
        }
    }

    companion object {
        private const val BATCH_SIZE = 32
        private const val PARALLELISM = 16
        private const val PORT_RACE_RETRIES = 1
    }
}

private val PROBE_LOOPBACK = InetAddress.getByName("127.0.0.1")

private fun allocateProbePorts(count: Int): List<Int> {
    require(count >= 0)
    val sockets = ArrayList<ServerSocket>(count)
    return try {
        repeat(count) {
            val socket = ServerSocket()
            sockets.add(socket)
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(PROBE_LOOPBACK, 0), 1)
        }
        sockets.map(ServerSocket::getLocalPort)
    } finally {
        sockets.forEach { runCatching { it.close() } }
    }
}

internal fun isProbePortBindCollision(line: String, ports: List<Int>): Boolean {
    val message = line.lowercase(Locale.ROOT)
    val loopbackPortMentioned = ports.any { port ->
        Regex("\\b(?:listen\\s+(?:tcp[46]?\\s+)?|binding\\s+)(?:127\\.0\\.0\\.1|localhost):$port(?=[:\\s]|$)")
            .containsMatchIn(message)
    }
    if (!loopbackPortMentioned) return false
    return "address already in use" in message ||
        "only one usage of each socket address" in message ||
        "eaddrinuse" in message ||
        "address is already in use" in message
}

private fun isProbePortReady(port: Int): Boolean = runCatching {
    Socket().use { it.connect(InetSocketAddress(PROBE_LOOPBACK, port), 50) }
}.isSuccess

private fun shutdownProbeWorkers(workers: ExecutorService) {
    workers.shutdownNow()
    check(workers.awaitTermination(2, TimeUnit.SECONDS)) { "Не удалось завершить проверку серверов." }
}
