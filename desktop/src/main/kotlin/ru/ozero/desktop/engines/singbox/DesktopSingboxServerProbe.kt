package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.vpn.core.DesktopProbeWorker

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.engines.warp.WarpSocksSocketFactory
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.engines.gfvpn.GfVpnIpv4Endpoints
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.ImportedXhttpXrayConfig
import ru.ozero.singboxfmt.VLESSBean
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

internal fun probeRunningXhttpSession(session: ProxyEngineSession, timeoutMs: Int = 3_000): Boolean {
    val credentials = checkNotNull(session.socksCredentials)
    require(session.host == "127.0.0.1")
    val client = SingboxHttp204RoutedProbe(
        timeoutMs = timeoutMs,
        routedSocket = { _, port ->
            WarpSocksSocketFactory(port, credentials.username, credentials.password, timeoutMs).createSocket()
        },
    )
    return runCancellableXhttpProbe(timeoutMs) { cancellation, deadline ->
        session.isAlive() && client.probeUntil(session.port, deadline, cancellation) is RoutedProbeResult.Success &&
            session.isAlive()
    }
}

internal fun runCancellableXhttpProbe(
    timeoutMs: Int,
    probe: (RoutedProbeCancellation, Long) -> Boolean,
): Boolean {
    require(timeoutMs > 0)
    val cancellation = RoutedProbeCancellation()
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
    val task = FutureTask {
        probe(cancellation, deadline)
    }
    return try {
        Thread(task, "ozero-xhttp-start-probe").apply { isDaemon = true; start() }
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) false else task.get(remaining, TimeUnit.NANOSECONDS)
    } catch (_: TimeoutException) {
        false
    } catch (_: ExecutionException) {
        false
    } finally {
        task.cancel(true)
        cancellation.cancel()
    }
}

internal class DesktopXhttpProbeOwner(
    val start: () -> ProxyEngineSession,
    val close: () -> Unit,
)

private fun createDesktopXhttpProbe(bean: VLESSBean, ipv6Enabled: Boolean): DesktopXhttpProbeOwner {
    val hosts = GfVpnIpv4Endpoints(ipv6Enabled = ipv6Enabled)
        .resolve(listOf(bean.serverAddress))[bean.serverAddress].orEmpty()
    require(hosts.isNotEmpty()) { "No upstream address" }
    val engine = ImportedXhttpDesktopEngine.create(GfVpnV2Runtime.bundled(), bean, hosts, ipv6Enabled)
    return DesktopXhttpProbeOwner({ engine.start("") }, engine::close)
}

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
    private val createXhttp: (VLESSBean, Boolean) -> DesktopXhttpProbeOwner = ::createDesktopXhttpProbe,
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
    private val idleCallbacks = ConcurrentLinkedQueue<() -> Unit>()
    val busy: Boolean get() = active.get() != null

    internal fun whenIdle(callback: () -> Unit) {
        idleCallbacks.add(callback)
        notifyIdle()
    }

    private fun notifyIdle() {
        if (!busy) while (true) (idleCallbacks.poll() ?: break).invoke()
    }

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
            val distinct = profiles.distinctBy(DesktopSubscriptionProfile::id)
            if (distinct.isEmpty()) return false
            val (candidates, rejected) = planDesktopServerProbes(distinct.filter { it.importedXhttpJson == null }, ipv6Enabled)
            if (rejected.isNotEmpty()) onResults(rejected)
            var supported = candidates.isNotEmpty()
            if (candidates.isNotEmpty() && !scan.cancellation.isCancelled()) {
                val runtime = extract().also { scan.runtime = it }
                if (scan.cancellation.isCancelled()) return false
                val process = createProcess(runtime).also { scan.process = it }
                val credentials = SocksCredentials(UUID.randomUUID().toString(), UUID.randomUUID().toString())
                val batchRunner = BatchRunner(scan, process, runtime, ipv6Enabled, timeoutSeconds * 1_000, credentials)
                for (batch in candidates.chunked(BATCH_SIZE)) {
                    if (scan.cancellation.isCancelled()) break
                    batchRunner.run(batch, onResults)
                }
            }
            val xhttpProfiles = distinct.filter { it.importedXhttpJson != null }
            for ((index, profile) in xhttpProfiles.withIndex()) {
                if (scan.cancellation.isCancelled()) break
                val bean = runCatching {
                    require(profile.profileJson.isEmpty())
                    checkNotNull(profile.importedXhttpBean()).also { ImportedXhttpXrayConfig.node(it) }
                }.getOrNull()
                if (bean == null) {
                    onResults(mapOf(profile.id to DesktopServerProbeResult(unsupported = true)))
                    continue
                }
                supported = true
                val result = measureXhttp(scan, bean, ipv6Enabled, timeoutSeconds * 1_000)
                if (!scan.cancellation.isCancelled()) onResults(mapOf(profile.id to result))
                if (scan.pendingXhttp.get() && index < xhttpProfiles.lastIndex) {
                    try {
                        check(scan.xhttpFinished.await(timeoutSeconds.toLong(), TimeUnit.SECONDS)) {
                            "Не удалось дождаться остановки тестового Xray. Проверка прервана."
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                if (!scan.pendingXhttp.get()) {
                    check(scan.xhttpOwner == null) { "Не удалось остановить тестовый Xray." }
                }
            }
            if (!supported) return false
        } finally {
            scan.worker.detach()
            scan.cancelSockets()
            // runInterruptible may have interrupted this thread. Always attempt owned cleanup.
            val interrupted = Thread.interrupted()
            try {
                scan.runFinished.set(true)
                if (!scan.pendingXhttp.get()) {
                    check(cleanup(scan)) { "Не удалось остановить тестовый sing-box. Повторите остановку." }
                }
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

    private fun measureXhttp(
        scan: Scan,
        bean: VLESSBean,
        ipv6Enabled: Boolean,
        timeoutMs: Int,
    ): DesktopServerProbeResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        val token = scan.registerProbe()
        val result = CompletableFuture<DesktopServerProbeResult>()
        val probeWorker = AtomicReference<DesktopProbeWorker?>()
        val finished = CountDownLatch(1)
        scan.xhttpFinished = finished
        scan.pendingXhttp.set(true)
        val thread = Thread({
            val worker = DesktopProbeWorker(Thread.currentThread()).also { probeWorker.set(it) }
            var measured: DesktopServerProbeResult? = null
            var failure: Exception? = null
            try {
                fun remainingMillis(): Int {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0 || token.isCancelled()) throw TimeoutException()
                    return TimeUnit.NANOSECONDS.toMillis(remaining - 1).toInt() + 1
                }
                remainingMillis()
                val owner = createXhttp(bean, ipv6Enabled).also { scan.xhttpOwner = it }
                remainingMillis()
                val session = owner.start()
                val remaining = remainingMillis()
                val outcome = probe(session.port, remaining, checkNotNull(session.socksCredentials), token)
                remainingMillis()
                measured = if (session.isAlive()) outcome else DesktopServerProbeResult(reason = RoutedProbeResult.Reason.CONNECT)
            } catch (error: Exception) {
                failure = error
            } finally {
                worker.cleanup {
                    val closeFailure = runCatching { scan.xhttpOwner?.close?.invoke() }.exceptionOrNull()
                    if (closeFailure == null) scan.xhttpOwner = null
                    else if (failure == null) failure = IllegalStateException("XHTTP cleanup failed", closeFailure)
                }
                worker.detach()
                scan.pendingXhttp.set(false)
                finished.countDown()
                if (scan.runFinished.get()) cleanup(scan)
            }
            failure?.let(result::completeExceptionally) ?: result.complete(checkNotNull(measured))
        }, "ozero-xhttp-probe").apply { isDaemon = true }
        try {
            thread.start()
        } catch (failure: Throwable) {
            scan.pendingXhttp.set(false)
            scan.releaseProbe(token)
            throw failure
        }
        return try {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw TimeoutException()
            result.get(remaining, TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT)
        } catch (_: ExecutionException) {
            DesktopServerProbeResult(reason = if (System.nanoTime() >= deadline) {
                RoutedProbeResult.Reason.TIMEOUT
            } else RoutedProbeResult.Reason.CONNECT)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            DesktopServerProbeResult(reason = RoutedProbeResult.Reason.CONNECT)
        } finally {
            scan.releaseProbe(token)
            if (scan.pendingXhttp.get()) probeWorker.get()?.requestCancellation()
        }
    }

    private fun cleanup(scan: Scan): Boolean {
        if (scan.pendingXhttp.get()) return false
        val result = synchronized(scan) {
        if (active.get() !== scan) return@synchronized true
        if (runCatching { scan.xhttpOwner?.close?.invoke() }.isFailure) return@synchronized false
        scan.xhttpOwner = null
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
        if (result) notifyIdle()
        return result
    }

    private class Scan(worker: Thread) {
        @Volatile var cancelRequested = false
        val cancellation = RoutedProbeCancellation()
        val finished = CountDownLatch(1)
        val worker = DesktopProbeWorker(worker)
        var runtime: BundledSingboxRuntime? = null
        var process: DesktopSingboxProcess? = null
        var xhttpOwner: DesktopXhttpProbeOwner? = null
        val pendingXhttp = AtomicBoolean()
        var xhttpFinished = CountDownLatch(0)
        val runFinished = AtomicBoolean()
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
