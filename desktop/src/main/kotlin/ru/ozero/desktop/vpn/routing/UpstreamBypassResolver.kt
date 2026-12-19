package ru.ozero.desktop.vpn.routing

import java.net.IDN
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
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

    constructor() : this(defaultBackend(), DEFAULT_TOTAL_TIMEOUT_MILLIS)

    fun resolve(hostnames: List<String>): List<String> = resolve(hostnames, emptyList())

    /** Resolves required and optional hostnames concurrently under one overall deadline. */
    fun resolve(hostnames: List<String>, optionalHostnames: List<String>): List<String> =
        resolve(hostnames, optionalHostnames, totalTimeoutMillis)

    internal fun resolveWithTimeout(hostnames: List<String>, timeoutMillis: Long): List<String> =
        resolve(hostnames, emptyList(), timeoutMillis)

    private fun resolve(hostnames: List<String>, optionalHostnames: List<String>, timeoutMillis: Long): List<String> {
        require(hostnames.isNotEmpty()) { "At least one explicit upstream hostname or IP is required" }
        require(timeoutMillis > 0) { "Upstream DNS deadline must be positive" }
        val requiredHosts = hostnames.map(::normalizeHost).toSortedSet()
        val optionalHosts = normalizeOptionalHosts(optionalHostnames, requiredHosts)
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val cancellation = UpstreamDnsCancellation()
        val batch = ResolutionBatch()

        try {
            scheduleHostnameLookups(requiredHosts, optionalHosts, cancellation, batch)
            awaitHostnameLookups(batch, deadline)
        } catch (failure: TimeoutException) {
            throw RouteConfigurationException(
                "Could not resolve required upstream hosts before the DNS deadline",
                failure,
            )
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RouteConfigurationException("Upstream DNS resolution was interrupted", failure)
        } finally {
            cancel(batch.pending, cancellation)
        }

        return batch.routes.toList()
    }

    private fun normalizeOptionalHosts(optionalHostnames: List<String>, requiredHosts: Set<String>): Set<String> =
        optionalHostnames.mapNotNull { host -> runCatching { normalizeHost(host) }.getOrNull() }
            .toSortedSet() - requiredHosts

    private fun scheduleHostnameLookups(
        requiredHosts: Set<String>,
        optionalHosts: Set<String>,
        cancellation: UpstreamDnsCancellation,
        batch: ResolutionBatch,
    ) {
        requiredHosts.forEach { scheduleHost(it, required = true, cancellation, batch) }
        optionalHosts.forEach { scheduleHost(it, required = false, cancellation, batch) }
    }

    private fun scheduleHost(
        host: String,
        required: Boolean,
        cancellation: UpstreamDnsCancellation,
        batch: ResolutionBatch,
    ) {
        if (!isNumericAddressCandidate(host)) {
            return scheduleHostnameLookup(host, required, cancellation, batch)
        }
        val numericAddress = try {
            parseNumericAddress(host)
        } catch (failure: Exception) {
            if (required) throw failure else return
        } ?: return
        val route = routeFor(numericAddress)
        if (required) {
            includeRoutes(batch.routes, listOf(route), required = true)
        } else {
            batch.optionalNumericRoutes +=
                route
        }
    }

    private fun isNumericAddressCandidate(host: String): Boolean =
        host.contains(':') || host.all { it.isDigit() || it == '.' }

    private fun scheduleHostnameLookup(
        host: String,
        required: Boolean,
        cancellation: UpstreamDnsCancellation,
        batch: ResolutionBatch,
    ) {
        try {
            batch.pending += PendingHost(
                required = required,
                future = executor.submit<List<String>> { resolveHostnameRoutes(host, cancellation) },
            )
        } catch (failure: RejectedExecutionException) {
            if (required) throw RouteConfigurationException("Secure upstream DNS is at capacity", failure)
        }
    }

    private fun resolveHostnameRoutes(hostname: String, cancellation: UpstreamDnsCancellation): List<String> =
        lookupHostname(hostname, cancellation).map(::routeForAddress).also { routes ->
            if (routes.isEmpty()) {
                throw RouteConfigurationException("DNS returned no addresses for an upstream hostname")
            }
        }

    private fun routeForAddress(address: InetAddress): String {
        val ip = try {
            RouteInputs.ip(address.hostAddress)
        } catch (failure: Exception) {
            throw RouteConfigurationException("DNS returned a non-numeric upstream address", failure)
        }
        return "${ip.literal}/${ip.prefixBits}"
    }

    private fun awaitHostnameLookups(batch: ResolutionBatch, deadline: Long) {
        for (requiredPhase in listOf(true, false)) {
            if (!requiredPhase) {
                batch.optionalNumericRoutes.forEach { route ->
                    includeRoutes(batch.routes, listOf(route), required = false)
                }
            }
            batch.pending.filter { it.required == requiredPhase }.forEach { item ->
                awaitHostnameLookup(item, deadline, batch.routes)
            }
        }
    }

    private fun awaitHostnameLookup(item: PendingHost, deadline: Long, routes: MutableSet<String>) {
        val remainingNanos = deadline - nanoTime()
        if (remainingNanos <= 0) {
            if (item.required) throw TimeoutException("Upstream DNS resolution exceeded its total deadline")
            return
        }
        try {
            includeRoutes(routes, item.future.get(remainingNanos, TimeUnit.NANOSECONDS), item.required)
        } catch (failure: TimeoutException) {
            if (item.required) throw failure
        } catch (failure: ExecutionException) {
            if (item.required) throw requiredHostnameFailure(failure)
        }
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
        if (unfinished.isNotEmpty()) {
            cancellation.cancel()
            backend.cancelPending()
        }
    }

    private fun lookupHostname(hostname: String, cancellation: UpstreamDnsCancellation): Array<InetAddress> = try {
        backend.lookup(hostname, cancellation)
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
        if (host.contains(':') || host.all { it.isDigit() || it == '.' }) return host

        val absolute = host.endsWith('.')
        val domain = if (absolute) host.dropLast(1) else host
        require(domain.isNotEmpty()) { "Upstream hostname must not be empty" }
        val ascii = try {
            IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid upstream hostname", failure)
        }.lowercase(Locale.ROOT)
        val labels = ascii.split('.')
        require(ascii.length <= MAX_HOSTNAME_LENGTH && labels.all(::isValidLabel)) {
            "Invalid upstream hostname"
        }
        return ascii + if (absolute) "." else ""
    }

    private fun isValidLabel(label: String): Boolean =
        label.length in 1..MAX_LABEL_LENGTH &&
            label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' }

    private fun parseNumericAddress(host: String): IpAddress? = when {
        host.contains(':') -> RouteInputs.ip(host)
        host.all { it.isDigit() || it == '.' } -> RouteInputs.ip(host)
        else -> null
    }

    private fun routeFor(address: IpAddress): String = "${address.literal}/${address.prefixBits}"

    private fun includeRoutes(routes: MutableSet<String>, hostRoutes: List<String>, required: Boolean) {
        if ((routes + hostRoutes).size > RoutePlan.MAX_PLAN_ENTRIES) {
            if (required) {
                throw RouteConfigurationException("Resolved required upstream endpoints exceed the route plan limit")
            }
            return
        }
        routes += hostRoutes
    }

    private companion object {
        const val MAX_HOSTNAME_LENGTH = 253
        const val MAX_LABEL_LENGTH = 63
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

        fun defaultBackend(): LookupBackend {
            val resolver = DnsOverHttpsUpstreamResolver()
            return LookupBackend(resolver::lookup, {})
        }
    }

    private data class PendingHost(val required: Boolean, val future: Future<List<String>>)

    private data class ResolutionBatch(
        val routes: MutableSet<String> = sortedSetOf(),
        val pending: MutableList<PendingHost> = mutableListOf(),
        val optionalNumericRoutes: MutableList<String> = mutableListOf(),
    )

    private data class LookupBackend(
        val lookup: (String, UpstreamDnsCancellation) -> Array<InetAddress>,
        val cancelPending: () -> Unit,
    )
}
