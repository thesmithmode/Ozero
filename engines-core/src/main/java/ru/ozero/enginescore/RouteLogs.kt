package ru.ozero.enginescore

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RouteNetwork { TCP, UDP }
enum class RoutePath { DIRECT, PROXY, CHAIN }
enum class RouteOutbound {
    DIRECT, VLESS, VMESS, TROJAN, SHADOWSOCKS, HYSTERIA2, TUIC, ANYTLS, SOCKS, HTTP, WIREGUARD, WARP,
}

data class RouteLogEvent(
    val sequence: Long,
    val network: RouteNetwork,
    val path: RoutePath,
    val timestampMs: Long = System.currentTimeMillis(),
    val outbound: RouteOutbound? = null,
)

class RouteLogBuffer(private val capacity: Int = 100) {
    init {
        require(capacity > 0)
    }

    private var sequence = 0L
    private val mutableEvents = MutableStateFlow<List<RouteLogEvent>>(emptyList())
    val events: StateFlow<List<RouteLogEvent>> = mutableEvents.asStateFlow()

    @Synchronized
    fun record(network: RouteNetwork, path: RoutePath, outbound: RouteOutbound? = null) {
        val event = RouteLogEvent(++sequence, network, path, outbound = outbound)
        mutableEvents.value = (mutableEvents.value + event).takeLast(capacity)
    }

    @Synchronized
    fun clear() {
        mutableEvents.value = emptyList()
    }

    @Synchronized
    fun reset() {
        sequence = 0L
        mutableEvents.value = emptyList()
    }
}

object RouteLogs {
    val buffer = RouteLogBuffer()
}

fun formatRouteLogEvent(event: RouteLogEvent): String =
    "#${event.sequence} ${event.network} ${event.path}${event.outbound?.let { " $it" }.orEmpty()}"

fun encodeRouteLogEvent(event: RouteLogEvent): String =
    "${event.sequence}|${event.network.name}|${event.path.name}|${event.timestampMs}|${event.outbound?.name.orEmpty()}"

fun decodeRouteLogEvent(value: String): RouteLogEvent? {
    val fields = value.split('|')
    if (fields.size != 5) return null
    val sequence = fields[0].toLongOrNull()?.takeIf { it > 0 } ?: return null
    val network = RouteNetwork.entries.firstOrNull { it.name == fields[1] } ?: return null
    val path = RoutePath.entries.firstOrNull { it.name == fields[2] } ?: return null
    val timestamp = fields[3].toLongOrNull()?.takeIf { it >= 0 } ?: return null
    val outbound = if (fields[4].isEmpty()) {
        null
    } else {
        RouteOutbound.entries.firstOrNull { it.name == fields[4] } ?: return null
    }
    return RouteLogEvent(sequence, network, path, timestamp, outbound)
}
