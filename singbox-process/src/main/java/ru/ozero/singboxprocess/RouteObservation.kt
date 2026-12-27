package ru.ozero.singboxprocess

import java.lang.reflect.Proxy
import org.json.JSONObject
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.RoutePath

internal fun enableRouteObservation(config: String): String {
    val root = JSONObject(config)
    if (!root.has("outbounds")) return config
    val experimental = root.optJSONObject("experimental") ?: if (root.has("experimental")) {
        return config
    } else {
        JSONObject().also { root.put("experimental", it) }
    }
    if (!experimental.has("clash_api")) experimental.put("clash_api", JSONObject())
    return root.toString()
}

internal fun validatedObservationConfig(config: String, enabled: Boolean, check: (String) -> Unit): String {
    val candidate = if (enabled) runCatching { enableRouteObservation(config) }.getOrDefault(config) else config
    try {
        check(candidate)
        return candidate
    } catch (error: Exception) {
        if (candidate == config) throw error
        check(config)
        return config
    }
}

internal fun classifyRoute(network: String, outboundType: String): Pair<RouteNetwork, RoutePath>? {
    val kind = when (network.lowercase()) {
        "tcp" -> RouteNetwork.TCP
        "udp" -> RouteNetwork.UDP
        else -> return null
    }
    val path = when (outboundType.lowercase()) {
        "direct" -> RoutePath.DIRECT
        "vless", "vmess", "trojan", "shadowsocks", "hysteria2", "tuic", "anytls", "socks", "http", "wireguard" ->
            RoutePath.PROXY
        else -> return null
    }
    return kind to path
}

/** Uses only the existing libbox Unix command socket. Native metadata is never retained. */
internal class RouteObservation(private val findClass: (String) -> Class<*> = Class::forName) {
    private val lock = Any()
    private var closed = false
    private var client: Any? = null

    fun start() {
        Thread({
            runCatching {
                val handlerType = findClass("io.nekohasekai.libbox.CommandClientHandler")
                val handler = Proxy.newProxyInstance(handlerType.classLoader, arrayOf(handlerType)) { _, method, args ->
                    if (method.name == "writeConnectionEvents") {
                        args?.firstOrNull()?.let { writeEvents(it) }
                    }
                    null
                }
                val optionsType = findClass("io.nekohasekai.libbox.CommandClientOptions")
                val options = optionsType.getConstructor().newInstance()
                optionsType.getMethod("addCommand", Int::class.javaPrimitiveType).invoke(options, 4)
                val libbox = findClass("io.nekohasekai.libbox.Libbox")
                val connection = libbox.getMethod("newCommandClient", handlerType, optionsType)
                    .invoke(null, handler, options)
                synchronized(lock) {
                    if (closed) return@runCatching
                    client = connection
                }
                connection.javaClass.getMethod("connect").invoke(connection)
                if (synchronized(lock) { closed }) {
                    runCatching { connection.javaClass.getMethod("disconnect").invoke(connection) }
                }
            }
        }, "route-observation").apply {
            isDaemon = true
            start()
        }
    }

    fun close() {
        val connection = synchronized(lock) {
            closed = true
            val previous = client
            client = null
            RouteLogs.buffer.reset()
            previous
        }
        connection?.let { runCatching { it.javaClass.getMethod("disconnect").invoke(it) } }
    }

    private fun writeEvents(events: Any) {
        runCatching {
            val iterator = events.javaClass.getMethod("iterator").invoke(events)
            val iteratorType = findClass("io.nekohasekai.libbox.ConnectionEventIterator")
            val hasNext = iteratorType.getMethod("hasNext")
            val next = iteratorType.getMethod("next")
            while (hasNext.invoke(iterator) == true) {
                val event = next.invoke(iterator) ?: continue
                if ((event.javaClass.getMethod("getType").invoke(event) as Number).toInt() != 0) continue
                val connection = event.javaClass.getMethod("getConnection").invoke(event) ?: continue
                val network = connection.javaClass.getMethod("getNetwork").invoke(connection) as? String ?: continue
                val outbound =
                    connection.javaClass.getMethod("getOutboundType").invoke(connection) as? String
                        ?: continue
                val (routeNetwork, path) = classifyRoute(network, outbound) ?: continue
                synchronized(lock) {
                    if (!closed) {
                        RouteLogs.buffer.record(
                            routeNetwork,
                            path,
                            RouteOutbound.entries.firstOrNull { it.name.equals(outbound, ignoreCase = true) },
                        )
                    }
                }
            }
        }
    }
}
