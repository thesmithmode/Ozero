package ru.ozero.desktop.engines.gfvpn

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import ru.ozero.desktop.vpn.routing.DnsOverHttpsUpstreamResolver
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutingHostname
import ru.ozero.desktop.vpn.routing.UpstreamDnsCancellation

/** Resolves selected endpoints before handover using pinned HTTPS DNS. */
internal class GfVpnIpv4Endpoints(
    lookup: ((String, UpstreamDnsCancellation) -> Array<InetAddress>)? = null,
    private val timeoutMillis: Long = 15_000,
    private val ipv6Enabled: Boolean = false,
) {
    private val resolver = DnsOverHttpsUpstreamResolver(ipv4Only = !ipv6Enabled)
    private val lookup: (String, UpstreamDnsCancellation) -> Array<InetAddress> =
        lookup ?: if (ipv6Enabled) resolver::lookup else resolver::lookupIpv4

    fun resolve(hosts: List<String>): Map<String, List<String>> {
        val unique = hosts.distinct()
        if (unique.isEmpty()) return emptyMap()
        val executor = Executors.newFixedThreadPool(unique.size.coerceAtMost(MAX_WORKERS)) { task ->
            Thread(task, "ozero-gfvpn-bootstrap").apply { isDaemon = true }
        }
        val cancellation = UpstreamDnsCancellation()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        // A stalled DoH queue must not discard a later pack's ready-to-dial IP literal.
        val pending = unique.associateWith { host ->
            if (RoutingHostname.isNumericCandidate(host)) {
                CompletableFuture.completedFuture(literalAddresses(host))
            } else {
                executor.submit<List<String>> {
                    lookup(host, cancellation).filter { ipv6Enabled || it is Inet4Address }
                        .map { it.hostAddress }.distinct()
                }
            }
        }
        try {
            return pending.mapNotNull { (host, future) ->
                val remaining = deadline - System.nanoTime()
                try {
                    val addresses = when {
                        future.isDone -> future.get()
                        remaining > 0 -> future.get(remaining, TimeUnit.NANOSECONDS)
                        else -> emptyList()
                    }
                    addresses.takeIf { it.isNotEmpty() }?.let { host to it }
                } catch (_: ExecutionException) {
                    null
                } catch (_: TimeoutException) {
                    null
                }
            }.toMap()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        } finally {
            cancellation.cancel()
            pending.values.forEach { it.cancel(true) }
            executor.shutdownNow()
        }
    }

    private fun literalAddresses(host: String): List<String> = try {
        val address = RouteInputs.ip(host)
        if (ipv6Enabled || address.family == 4) listOf(address.literal) else emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    private companion object {
        const val MAX_WORKERS = 8
    }
}

/** Keeps the original hostname for TLS and transport headers when replacing the dial address. */
internal fun GfVpnNode.withIpv4Address(address: String): GfVpnNode = copy(
    host = address,
    sni = sni.ifEmpty {
        if (protocol == GfVpnProtocol.HYSTERIA2) host else hostHeader.ifEmpty { host }
    },
    // Match the Host fallback in Xray-core v26.11.9's websocket, httpupgrade and
    // splithttp dialers before replacing the original destination with its IP.
    hostHeader = hostHeader.ifEmpty {
        val preferServerName = when (network) {
            "ws", "httpupgrade" -> security == "tls"
            "xhttp" -> security == "tls" || security == "reality"
            else -> false
        }
        if (preferServerName && sni.isNotEmpty()) sni else host
    },
)

internal fun ipv4Probe(
    addresses: Map<String, List<String>>,
    probe: GfVpnLatencyProbe,
    onReachableAddress: (GfVpnNode, String) -> Unit = { _, _ -> },
): GfVpnLatencyProbe = GfVpnLatencyProbe { node ->
    addresses[node.host].orEmpty().firstNotNullOfOrNull { address ->
        if (Thread.currentThread().isInterrupted) return@GfVpnLatencyProbe null
        val latency = probe.latencyMs(node.withIpv4Address(address))
        if (Thread.currentThread().isInterrupted) return@GfVpnLatencyProbe null
        latency?.also { onReachableAddress(node, address) }
    }
}
