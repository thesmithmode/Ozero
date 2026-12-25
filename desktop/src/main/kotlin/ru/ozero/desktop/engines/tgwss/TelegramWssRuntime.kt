package ru.ozero.desktop.engines.tgwss

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import okhttp3.Dns
import org.json.JSONObject
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DnsOverHttpsUpstreamResolver
import java.net.Inet4Address
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Owns the proxy and its physical underlay for exactly the lifetime of the WARP egress lease. */
internal class TelegramWssRuntime internal constructor(
    private val egress: Egress,
    private val proxy: Proxy,
) {
    constructor(warp: DesktopWarpConnection) : this(WarpEgress(warp), DesktopProxy())

    internal interface Egress {
        fun start(
            profile: DesktopWarpProfile,
            name: String,
            consent: Boolean,
            ipv6: Boolean,
            policyGroupId: String?,
        ): LeaseResult
        fun cancel()
        fun config(): String
        fun watchLoss(onLoss: () -> Unit): AutoCloseable
        fun close()
    }

    internal interface Proxy {
        fun start(config: String): ProxyEngineSession
        fun close()
    }

    internal enum class LeaseResult { ACTIVE, CANCELLED, FAILED, CLEANUP_PENDING, REJECTED }
    internal enum class State { STOPPED, STARTING, ACTIVE, STOPPING, FAILED }
    internal sealed interface Result {
        data object Active : Result
        data object Cancelled : Result
        data object Rejected : Result
        data class Failed(val cleanupComplete: Boolean) : Result
    }

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-tgwss-owner").apply { isDaemon = true }
    }

    @Volatile
    var state: State = State.STOPPED
        private set

    @Volatile
    var listenPort: Int? = null
        private set

    private var cancelled = false
    private var lostEgress = false
    private var cancellationRequests = 0
    private var pendingStop: CompletableFuture<Boolean>? = null
    private var closed = false
    private var generation = 0L
    private var ownedExit = CompletableFuture<Throwable>()

    internal fun exitSignal(): CompletionStage<Throwable> = synchronized(lock) { ownedExit }

    // Accessed only by the owner executor.
    private var ownsEgress = false
    private var ownsProxy = false
    private var watch: AutoCloseable? = null

    fun start(
        profile: DesktopWarpProfile,
        name: String,
        consent: Boolean,
        ipv6: Boolean,
        policyGroupId: String? = null,
    ): CompletableFuture<Result> = synchronized(lock) {
        if (closed || state != State.STOPPED || cancellationRequests != 0) {
            return@synchronized CompletableFuture.completedFuture(Result.Rejected)
        }
        cancelled = false
        lostEgress = false
        state = State.STARTING
        val attempt = ++generation
        ownedExit = CompletableFuture()
        val result = CompletableFuture<Result>()
        executor.execute {
            val outcome = try {
                startOwned(attempt, profile, name, consent, ipv6, policyGroupId)
            } catch (_: Exception) {
                finishFailed()
            }
            result.complete(outcome)
        }
        result
    }

    private fun startOwned(
        attempt: Long,
        profile: DesktopWarpProfile,
        name: String,
        consent: Boolean,
        ipv6: Boolean,
        policyGroupId: String?,
    ): Result {
        if (isCancelled(attempt)) return finishCancelled()
        return when (egress.start(profile, name, consent, ipv6, policyGroupId)) {
            LeaseResult.ACTIVE -> {
                ownsEgress = true
                startProxy(attempt)
            }
            LeaseResult.CANCELLED -> finishCancelled()
            LeaseResult.REJECTED -> finishRejected()
            LeaseResult.FAILED -> finishFailed()
            LeaseResult.CLEANUP_PENDING -> {
                ownsEgress = true
                finishFailed()
            }
        }
    }

    private fun startProxy(attempt: Long): Result {
        if (isCancelled(attempt)) return finishCancelled()
        val config = egress.config()
        if (isCancelled(attempt)) return finishCancelled()
        // A failed proxy start can retain resources for a subsequent close.
        ownsProxy = true
        val session = proxy.start(config)
        watch = egress.watchLoss { onLoss(attempt) }
        session.onExit?.whenComplete { _, _ -> onLoss(attempt) }
        val published = synchronized(lock) {
            if (cancelled || closed || generation != attempt) {
                false
            } else {
                listenPort = session.port
                state = State.ACTIVE
                true
            }
        }
        return if (published) Result.Active else finishCancelled()
    }

    private fun isCancelled(attempt: Long): Boolean = synchronized(lock) {
        cancelled || closed || generation != attempt
    }

    fun cancelStart(): Boolean {
        val cancel = synchronized(lock) {
            if (state != State.STARTING) {
                false
            } else {
                cancelled = true
                cancellationRequests++
                true
            }
        }
        if (cancel) requestEgressCancellation()
        return cancel
    }

    fun stop(): CompletableFuture<Boolean> {
        val cancel: Boolean
        val result = CompletableFuture<Boolean>()
        synchronized(lock) {
            pendingStop?.let { return it }
            if (state == State.STOPPED) return CompletableFuture.completedFuture(true)
            if (closed && executor.isShutdown) return CompletableFuture.completedFuture(state == State.STOPPED)
            cancel = state == State.STARTING
            if (cancel) cancellationRequests++
            pendingStop = result
            cancelled = true
            state = State.STOPPING
            executor.execute {
                val complete = cleanup()
                synchronized(lock) {
                    state = if (complete) State.STOPPED else State.FAILED
                    pendingStop = null
                }
                result.complete(complete)
            }
        }
        if (cancel) requestEgressCancellation()
        return result
    }

    private fun requestEgressCancellation() {
        try {
            egress.cancel()
        } catch (_: Exception) {
            // The owner still completes its pending start and reports the cleanup result.
        } finally {
            synchronized(lock) { cancellationRequests-- }
        }
    }

    fun stopAndClose(): Boolean {
        synchronized(lock) { closed = true }
        val complete = try {
            stop().get(30, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
        if (complete) executor.shutdown()
        return complete
    }

    private fun onLoss(attempt: Long) {
        val exit = synchronized(lock) {
            if (generation != attempt || state !in setOf(State.STARTING, State.ACTIVE)) return
            cancelled = true
            lostEgress = true
            state = State.STOPPING
            executor.execute {
                cleanup()
                synchronized(lock) { state = State.FAILED }
            }
            ownedExit
        }
        // Notify the policy TUN owner without holding the native owner's lock.
        // The policy runner keeps its protected routes when a child dies.
        exit.complete(IllegalStateException("Telegram WSS or its owned WARP egress stopped"))
    }

    private fun finishCancelled(): Result {
        val complete = cleanup()
        val lost = synchronized(lock) {
            if (state != State.STOPPING) state = if (complete) State.STOPPED else State.FAILED
            lostEgress
        }
        if (lost) return Result.Failed(complete)
        return if (complete) Result.Cancelled else Result.Failed(false)
    }

    private fun finishRejected(): Result {
        synchronized(lock) { if (state != State.STOPPING) state = State.STOPPED }
        return Result.Rejected
    }

    private fun finishFailed(): Result {
        val complete = cleanup()
        synchronized(lock) { if (state != State.STOPPING) state = State.FAILED }
        return Result.Failed(complete)
    }

    private fun cleanup(): Boolean {
        listenPort = null
        return try {
            watch?.close()
            watch = null
            if (ownsProxy) {
                proxy.close()
                ownsProxy = false
            }
            if (ownsEgress) {
                egress.close()
                ownsEgress = false
            }
            true
        } catch (_: Exception) {
            // Keep the remaining resources owned so stop can retry in dependency order.
            false
        }
    }

    internal class WarpEgress(
        private val warp: DesktopWarpConnection,
        private val watchDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : Egress {
        override fun start(
            profile: DesktopWarpProfile,
            name: String,
            consent: Boolean,
            ipv6: Boolean,
            policyGroupId: String?,
        ): LeaseResult =
            when (warp.connectEgressOnly(profile, name, consent, ipv6, policyGroupId).join()) {
                DesktopWarpConnection.StartupAttemptResult.Active -> LeaseResult.ACTIVE
                DesktopWarpConnection.StartupAttemptResult.Cancelled -> LeaseResult.CANCELLED
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete -> LeaseResult.FAILED
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending -> LeaseResult.CLEANUP_PENDING
                DesktopWarpConnection.StartupAttemptResult.NotStarted -> LeaseResult.REJECTED
            }

        override fun cancel() {
            warp.cancelConnect()
        }

        override fun config(): String = warp.createTelegramWssEngineConfig(
            "{}",
            fullLinuxFallback = System.getProperty("os.name").startsWith("Linux", ignoreCase = true),
        )
        override fun close() = warp.closeEgressSession()

        override fun watchLoss(onLoss: () -> Unit): AutoCloseable {
            val scope = CoroutineScope(SupervisorJob() + watchDispatcher)
            // Inspect StateFlow's current lease before startProxy can publish ACTIVE.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                warp.observedState.collect { snapshot ->
                    val activeStates = setOf(
                        DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                        DesktopWarpConnection.State.VERIFIED,
                    )
                    if (snapshot.snapshot.state !in activeStates) {
                        onLoss()
                    }
                }
            }
            return AutoCloseable { scope.cancel() }
        }
    }

    private class DesktopProxy : Proxy {
        private var engine: TelegramWssDesktopEngine? = null
        private var dnsTransport: DnsOverHttpsUpstreamResolver? = null

        override fun start(config: String): ProxyEngineSession {
            val settings = JSONObject(config)
            val transport = DnsOverHttpsUpstreamResolver(
                socketFactory = WarpSocksSocketFactory(
                    settings.getInt("warpSocksPort"),
                    settings.getString("warpSocksUsername"),
                    settings.getString("warpSocksPassword"),
                ),
                ipv4Only = true,
            )
            dnsTransport = transport
            val dns = telegramWssDns(transport)
            verifyTelegramWssDns(dns)
            val current = TelegramWssDesktopEngine(directSocketGuard = { false }, dns = dns)
            engine = current
            return current.start(config)
        }

        override fun close() {
            engine?.closeOwnedResources()
            engine = null
            dnsTransport?.close()
            dnsTransport = null
        }
    }
}

/** Refuse to publish a listener until its DNS can reach the pinned resolver over WARP. */
internal fun verifyTelegramWssDns(dns: Dns) {
    val addresses = dns.lookup(TelegramDestination(1, false).host)
    if (addresses.none { it is Inet4Address }) {
        throw UnknownHostException("TGWSS requires secure IPv4 DNS over WARP")
    }
}
