package ru.ozero.desktop.vpn.routing

import java.net.IDN
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class UpstreamBypassResolver private constructor(
    private val backend: LookupBackend,
    private val totalTimeoutMillis: Long,
    private val executor: ExecutorService = LOOKUP_EXECUTOR,
    private val nanoTime: () -> Long = System::nanoTime,
    private val ipv4Backend: LookupBackend? = null,
) {
    constructor(
        lookup: (String) -> Array<InetAddress>,
        totalTimeoutMillis: Long = DEFAULT_TOTAL_TIMEOUT_MILLIS,
        cancelPending: () -> Unit = {},
    ) : this(LookupBackend({ host, _ -> lookup(host) }, cancelPending), totalTimeoutMillis)

    internal constructor(
        scopedLookup: (String, UpstreamDnsCancellation) -> Array<InetAddress>,
        totalTimeoutMillis: Long = DEFAULT_TOTAL_TIMEOUT_MILLIS,
        executor: ExecutorService = LOOKUP_EXECUTOR,
        nanoTime: () -> Long = System::nanoTime,
    ) : this(LookupBackend(scopedLookup, {}), totalTimeoutMillis, executor, nanoTime)

    constructor() : this(defaultBackend(), DEFAULT_TOTAL_TIMEOUT_MILLIS, ipv4Backend = defaultBackend(true))

    internal constructor(
        scopedLookup: (String, UpstreamDnsCancellation) -> Array<InetAddress>,
        ipv4Lookup: (String, UpstreamDnsCancellation) -> Array<InetAddress>,
    ) : this(
        LookupBackend(scopedLookup, {}),
        DEFAULT_TOTAL_TIMEOUT_MILLIS,
        ipv4Backend = LookupBackend(ipv4Lookup, {}),
    )

    internal constructor(ipv4Only: Boolean) : this(defaultBackend(ipv4Only), DEFAULT_TOTAL_TIMEOUT_MILLIS)

    fun resolve(hostnames: List<String>): List<String> = resolve(hostnames, emptyList())

    fun resolve(hostnames: List<String>, ipv6Enabled: Boolean): List<String> =
        resolve(hostnames, emptyList(), totalTimeoutMillis, ipv6Enabled)

    /** Resolves required and optional hostnames concurrently under one overall deadline. */
    fun resolve(hostnames: List<String>, optionalHostnames: List<String>): List<String> =
        resolve(hostnames, optionalHostnames, totalTimeoutMillis)

    internal fun resolveWithTimeout(hostnames: List<String>, timeoutMillis: Long): List<String> =
        resolve(hostnames, emptyList(), timeoutMillis)

    private fun resolve(
        hostnames: List<String>,
        optionalHostnames: List<String>,
        timeoutMillis: Long,
        ipv6Enabled: Boolean = true,
    ): List<String> = resolveBatch(hostnames, optionalHostnames, timeoutMillis, ipv6Enabled, false).routes.toList()

    /** Maps each admitted hostname to exactly the routes retained by the bounded batch. */
    internal fun resolveHostRoutes(
        requiredHosts: List<String>,
        optionalHosts: List<String>,
        ipv6Enabled: Boolean,
    ): Map<String, List<String>> =
        resolveBatch(requiredHosts, optionalHosts, totalTimeoutMillis, ipv6Enabled, true).hostRoutes.toMap()

    private fun resolveBatch(
        hostnames: List<String>,
        optionalHostnames: List<String>,
        timeoutMillis: Long,
        ipv6Enabled: Boolean,
        propagateWorkerCancellation: Boolean,
    ): ResolutionBatch {
        require(hostnames.isNotEmpty()) { "At least one explicit upstream hostname or IP is required" }
        require(timeoutMillis > 0) { "Upstream DNS deadline must be positive" }
        val requiredHosts = hostnames.map(::normalizeHost).toSortedSet()
        val optionalHosts = normalizeOptionalHosts(optionalHostnames, requiredHosts)
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val cancellation = UpstreamDnsCancellation()
        val batch = ResolutionBatch()

        try {
            scheduleHostnameLookups(requiredHosts, optionalHosts, cancellation, batch, ipv6Enabled)
            awaitHostnameLookups(batch, deadline, propagateWorkerCancellation)
        } catch (failure: TimeoutException) {
            throw RouteConfigurationException(
                "Could not resolve required upstream hosts before the DNS deadline",
                failure,
            )
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            if (propagateWorkerCancellation) throw failure
            throw RouteConfigurationException("Upstream DNS resolution was interrupted", failure)
        } finally {
            cancel(batch.pending, cancellation)
        }

        return batch
    }

    private fun normalizeOptionalHosts(optionalHostnames: List<String>, requiredHosts: Set<String>): Set<String> =
        optionalHostnames.mapNotNull { host -> runCatching { normalizeHost(host) }.getOrNull() }
            .toSortedSet() - requiredHosts

    private fun scheduleHostnameLookups(
        requiredHosts: Set<String>,
        optionalHosts: Set<String>,
        cancellation: UpstreamDnsCancellation,
        batch: ResolutionBatch,
        ipv6Enabled: Boolean,
    ) {
        requiredHosts.forEach { scheduleHost(it, required = true, cancellation, batch, ipv6Enabled) }
        optionalHosts.forEach { scheduleHost(it, required = false, cancellation, batch, ipv6Enabled) }
    }

    private fun scheduleHost(
        host: String,
        required: Boolean,
        cancellation: UpstreamDnsCancellation,
        batch: ResolutionBatch,
        ipv6Enabled: Boolean,
    ) {
        if (!RoutingHostname.isNumericCandidate(host)) {
            return scheduleHostnameLookup(host, required, cancellation, batch, ipv6Enabled)
        }
        val numericAddress = try {
            RouteInputs.ip(host)
        } catch (failure: Exception) {
            if (required) throw failure else return
        }
        if (!ipv6Enabled && numericAddress.family == 6) {
            if (required) {
                throw RouteConfigurationException("A required upstream endpoint needs IPv6, which is disabled")
            }
            return
        }
        val route = routeFor(numericAddress)
        if (required) {
            includeHostRoutes(batch, host, listOf(route), required = true)
        } else {
            batch.optionalNumericRoutes += host to route
        }
    }

    private fun scheduleHostnameLookup(
        host: String,
        required: Boolean,
        cancellation: UpstreamDnsCancellation,
        batch: ResolutionBatch,
        ipv6Enabled: Boolean,
    ) {
        try {
            batch.pending += PendingHost(
                host = host,
                required = required,
                future = executor.submit<List<String>> { resolveHostnameRoutes(host, cancellation, ipv6Enabled) },
            )
        } catch (failure: RejectedExecutionException) {
            if (required) throw RouteConfigurationException("Secure upstream DNS is at capacity", failure)
        }
    }

    private fun resolveHostnameRoutes(
        hostname: String,
        cancellation: UpstreamDnsCancellation,
        ipv6Enabled: Boolean,
    ): List<String> {
        val routes = lookupHostname(hostname, cancellation, ipv6Enabled)
            .map(::routeForAddress)
            .filter { ipv6Enabled || ':' !in it }
        if (routes.isEmpty()) {
            throw RouteConfigurationException("DNS returned no enabled addresses for an upstream hostname")
        }
        return routes
    }

    private fun routeForAddress(address: InetAddress): String {
        val ip = try {
            RouteInputs.ip(address.hostAddress)
        } catch (failure: Exception) {
            throw RouteConfigurationException("DNS returned a non-numeric upstream address", failure)
        }
        return "${ip.literal}/${ip.prefixBits}"
    }

    private fun awaitHostnameLookups(batch: ResolutionBatch, deadline: Long, propagateWorkerCancellation: Boolean) {
        for (requiredPhase in listOf(true, false)) {
            if (!requiredPhase) {
                batch.optionalNumericRoutes.forEach { (host, route) ->
                    includeHostRoutes(batch, host, listOf(route), required = false)
                }
            }
            batch.pending.filter { it.required == requiredPhase }.forEach { item ->
                awaitHostnameLookup(item, deadline, batch, propagateWorkerCancellation)
            }
        }
    }

    private fun awaitHostnameLookup(
        item: PendingHost,
        deadline: Long,
        batch: ResolutionBatch,
        propagateWorkerCancellation: Boolean,
    ) {
        try {
            includeHostRoutes(batch, item.host, awaitRoutes(item.future, deadline), item.required)
        } catch (failure: TimeoutException) {
            if (item.required) throw failure
        } catch (failure: CancellationException) {
            if (item.required) throw RouteConfigurationException("Required upstream DNS lookup was cancelled", failure)
        } catch (failure: ExecutionException) {
            handleHostnameExecutionFailure(failure, item.required, propagateWorkerCancellation)
        }
    }

    private fun handleHostnameExecutionFailure(
        failure: ExecutionException,
        required: Boolean,
        propagateWorkerCancellation: Boolean,
    ) {
        val cause = failure.cause?.cause ?: failure.cause
        if (propagateWorkerCancellation && cause is InterruptedException) throw cause
        if (propagateWorkerCancellation && cause is CancellationException) throw cause
        if (required) throw requiredHostnameFailure(failure)
    }

    private fun awaitRoutes(future: Future<List<String>>, deadline: Long): List<String> {
        val remainingNanos = deadline - nanoTime()
        if (remainingNanos <= 0) throw TimeoutException("Upstream DNS resolution exceeded its total deadline")
        return future.get(remainingNanos, TimeUnit.NANOSECONDS)
    }

    private fun requiredHostnameFailure(failure: ExecutionException): Throwable {
        val cause = failure.cause ?: failure
        return if (cause is RouteConfigurationException) {
            cause
        } else {
            RouteConfigurationException("Could not resolve a required upstream hostname", cause)
        }
    }

    private fun cancel(pending: List<PendingHost>, cancellation: UpstreamDnsCancellation) {
        val unfinished = pending.filterNot { it.future.isDone }
        unfinished.forEach { it.future.cancel(true) }
        if (unfinished.isNotEmpty() || pending.any { it.future.isCancelled }) {
            cancellation.cancel()
            runCatching(backend.cancelPending)
        }
    }

    private fun lookupHostname(
        hostname: String,
        cancellation: UpstreamDnsCancellation,
        ipv6Enabled: Boolean,
    ): Array<InetAddress> = try {
        (if (ipv6Enabled) backend else ipv4Backend ?: backend).lookup(hostname, cancellation)
    } catch (failure: Exception) {
        throw RouteConfigurationException("Could not resolve an explicit upstream hostname", failure)
    }

    private fun normalizeHost(host: String): String {
        require(host.isNotBlank() && host.none(Char::isWhitespace)) {
            "Upstream hostname or IP must not contain whitespace"
        }
        require(host.none { it in "/\\?#@[]" }) {
            "Upstream endpoint must be a hostname or numeric IP without URL components"
        }
        require(host.count { it == ':' } != 1 || !host.substringAfter(':').all(Char::isDigit)) {
            "Upstream endpoint must not include a port"
        }
        if (RoutingHostname.isNumericCandidate(host)) return host

        val absolute = host.endsWith('.')
        val domain = if (absolute) host.dropLast(1) else host
        require(domain.isNotEmpty()) { "Upstream hostname must not be empty" }
        val ascii = try {
            IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid upstream hostname", failure)
        }.lowercase(Locale.ROOT)
        require(RoutingHostname.isValidAscii(ascii)) {
            "Invalid upstream hostname"
        }
        return ascii + if (absolute) "." else ""
    }

    private fun routeFor(address: IpAddress): String = "${address.literal}/${address.prefixBits}"

    private fun includeHostRoutes(batch: ResolutionBatch, host: String, hostRoutes: List<String>, required: Boolean) {
        if ((batch.routes + hostRoutes).size > RoutePlan.MAX_PLAN_ENTRIES) {
            if (required) {
                throw RouteConfigurationException("Resolved required upstream endpoints exceed the route plan limit")
            }
            return
        }
        batch.routes += hostRoutes
        batch.hostRoutes[host] = hostRoutes.distinct().sorted()
    }

    private companion object {
        const val DEFAULT_TOTAL_TIMEOUT_MILLIS = 15_000L
        const val MAX_LOOKUP_WORKERS = 8
        const val MAX_QUEUED_LOOKUPS = 64

        val LOOKUP_EXECUTOR = ThreadPoolExecutor(
            MAX_LOOKUP_WORKERS,
            MAX_LOOKUP_WORKERS,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue<Runnable>(MAX_QUEUED_LOOKUPS),
            ThreadFactory { task ->
                Thread(task, "ozero-upstream-dns").apply { isDaemon = true }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )

        fun defaultBackend(ipv4Only: Boolean = false): LookupBackend {
            val resolver = DnsOverHttpsUpstreamResolver(ipv4Only = ipv4Only)
            val lookup: (String, UpstreamDnsCancellation) -> Array<InetAddress> =
                if (ipv4Only) resolver::lookupIpv4 else resolver::lookup
            return LookupBackend(lookup, {})
        }
    }

    private data class PendingHost(val host: String, val required: Boolean, val future: Future<List<String>>)

    private data class ResolutionBatch(
        val routes: MutableSet<String> = sortedSetOf(),
        val pending: MutableList<PendingHost> = mutableListOf(),
        val optionalNumericRoutes: MutableList<Pair<String, String>> = mutableListOf(),
        val hostRoutes: MutableMap<String, List<String>> = linkedMapOf(),
    )

    private data class LookupBackend(
        val lookup: (String, UpstreamDnsCancellation) -> Array<InetAddress>,
        val cancelPending: () -> Unit,
    )
}
