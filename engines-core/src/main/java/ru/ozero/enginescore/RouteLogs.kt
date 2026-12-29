package ru.ozero.enginescore

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RouteNetwork { TCP, UDP }
enum class RoutePath { DIRECT, PROXY, CHAIN }
enum class RouteOutbound {
    DIRECT,
    VLESS,
    VMESS,
    TROJAN,
    SHADOWSOCKS,
    HYSTERIA2,
    TUIC,
    ANYTLS,
    SOCKS,
    HTTP,
    WIREGUARD,
    WARP,
}

data class RouteLogEvent(
    val sequence: Long,
    val network: RouteNetwork,
    val path: RoutePath,
    val timestampMs: Long = System.currentTimeMillis(),
    val outbound: RouteOutbound? = null,
    val via: List<RouteOutbound> = emptyList(),
)

class RouteLogBuffer(private val capacity: Int = 100, private val clock: () -> Long = System::nanoTime) {
    init {
        require(capacity > 0)
    }

    private var sequence = 0L
    private var generation = 0L
    private var timedEvents = emptyList<Pair<Long, RouteLogEvent>>()
    private val mutableEvents = MutableStateFlow<List<RouteLogEvent>>(emptyList())
    val events: StateFlow<List<RouteLogEvent>> = mutableEvents.asStateFlow()

    fun record(network: RouteNetwork, path: RoutePath, outbound: RouteOutbound? = null) {
        append(network, path, outbound, emptyList(), clock)
    }

    fun record(network: RouteNetwork, route: SingboxRoutes.Hop, clock: () -> Long = this.clock) {
        val via = generateSequence(route.upstream) { it.upstream }.map { it.outbound }.toList()
        append(network, route.path, route.outbound, via, clock)
    }

    @Synchronized
    fun generation(): Long = generation

    @Synchronized
    fun recordIfCurrent(network: RouteNetwork, route: SingboxRoutes.Hop, generation: Long) {
        if (generation == this.generation) record(network, route)
    }

    @Synchronized
    private fun append(
        network: RouteNetwork, path: RoutePath, outbound: RouteOutbound?, via: List<RouteOutbound>,
        clock: () -> Long,
    ) {
        val event = RouteLogEvent(++sequence, network, path, outbound = outbound, via = via)
        timedEvents = (timedEvents + (clock() to event)).takeLast(capacity)
        mutableEvents.value = timedEvents.map { it.second }
    }

    @Synchronized
    fun clear() {
        generation++
        timedEvents = emptyList()
        mutableEvents.value = emptyList()
    }

    @Synchronized
    fun clearBefore(cutoffNanos: Long) {
        timedEvents = timedEvents.filter { it.first >= cutoffNanos }
        mutableEvents.value = timedEvents.map { it.second }
    }

    @Synchronized
    fun reset() {
        generation++
        sequence = 0L
        timedEvents = emptyList()
        mutableEvents.value = emptyList()
    }
}

object RouteLogs {
    val buffer = RouteLogBuffer()
}

private fun RouteLogEvent.hops(separator: String): String = (listOfNotNull(outbound) + via).joinToString(separator)

fun formatRouteLogEvent(event: RouteLogEvent): String =
    "#${event.sequence} ${event.network} ${event.path} ${event.hops(" → ")}".trimEnd()

fun encodeRouteLogEvent(event: RouteLogEvent): String =
    "${event.sequence}|${event.network.name}|${event.path.name}|${event.timestampMs}|${event.hops(">")}"

fun decodeRouteLogEvent(value: String): RouteLogEvent? {
    val fields = value.split('|')
    if (fields.size != 5) return null
    val sequence = fields[0].toLongOrNull()?.takeIf { it > 0 } ?: return null
    val network = RouteNetwork.entries.firstOrNull { it.name == fields[1] } ?: return null
    val path = RoutePath.entries.firstOrNull { it.name == fields[2] } ?: return null
    val timestamp = fields[3].toLongOrNull()?.takeIf { it >= 0 } ?: return null
    val hops = decodeHops(fields[4], path) ?: return null
    return RouteLogEvent(sequence, network, path, timestamp, hops.firstOrNull(), hops.drop(1))
}

private fun decodeHops(field: String, path: RoutePath): List<RouteOutbound>? {
    if (field.isEmpty()) return emptyList()
    val names = field.split('>', limit = MAX_ROUTE_HOPS + 1)
    if (names.size > MAX_ROUTE_HOPS || (names.size > 1 && path != RoutePath.CHAIN)) return null
    return names.map { name -> RouteOutbound.entries.firstOrNull { it.name == name } ?: return null }
}
