package ru.ozero.singboxprocess

import java.lang.reflect.Proxy
import org.json.JSONObject
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.RoutePath
import ru.ozero.enginescore.SingboxRoutes
import ru.ozero.enginescore.singboxOutbound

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
    val type = singboxOutbound(outboundType) ?: return null
    val path = if (type == RouteOutbound.DIRECT) RoutePath.DIRECT else RoutePath.PROXY
    return kind to path
}

/** Uses the existing libbox command socket. Pending entries hold only a native ID and typed hops. */
internal class RouteObservation(
    private val catalog: SingboxRoutes,
    private val clock: () -> Long = System::nanoTime,
    private val findClass: (String) -> Class<*> = { Class.forName(it) },
) {
    private data class Pending(val network: RouteNetwork, val route: SingboxRoutes.Hop)

    private val lock = Any()
    private val pending = linkedMapOf<String, Pending>()
    private var closed = false
    private var client: Any? = null

    fun start() {
        Thread({
            runCatching {
                val handlerType = findClass("io.nekohasekai.libbox.CommandClientHandler")
                val handler = Proxy.newProxyInstance(handlerType.classLoader, arrayOf(handlerType)) { _, method, args ->
                    when (method.name) {
                        "writeConnectionEvents" -> args?.firstOrNull()?.let { writeEvents(it) }
                        "disconnected" -> synchronized(lock) { pending.clear() }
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
            pending.clear()
            val previous = client
            client = null
            RouteLogs.buffer.reset()
            previous
        }
        connection?.let { runCatching { it.javaClass.getMethod("disconnect").invoke(it) } }
    }

    private fun writeEvents(events: Any) {
        runCatching {
            if (events.read("getReset") == true) synchronized(lock) { pending.clear() }
            val iterator = events.javaClass.getMethod("iterator").invoke(events)
            val iteratorType = findClass("io.nekohasekai.libbox.ConnectionEventIterator")
            val hasNext = iteratorType.getMethod("hasNext")
            val next = iteratorType.getMethod("next")
            while (hasNext.invoke(iterator) == true) {
                val event = next.invoke(iterator) ?: continue
                synchronized(lock) {
                    if (closed) return
                    accept(event)
                }
            }
        }.onFailure { synchronized(lock) { pending.clear() } }
    }

    private fun accept(event: Any) {
        val id = (event.read("getID") as? String)?.takeIf { it.length in 1..64 } ?: return
        when ((event.read("getType") as? Number)?.toInt()) {
            NEW -> {
                pending.remove(id)
                val connection = event.read("getConnection") ?: return
                val attempt = identify(connection) ?: return
                if (connection.hasReply()) {
                    RouteLogs.buffer.record(attempt.network, attempt.route, clock)
                } else if (connection.read("getClosedAt") == 0L) {
                    if (pending.size >= MAX_PENDING) pending.remove(pending.keys.first())
                    pending[id] = attempt
                }
            }
            UPDATE -> {
                if ((event.read("getDownlinkDelta") as? Long ?: 0L) > 0) {
                    pending.remove(id)?.let { RouteLogs.buffer.record(it.network, it.route, clock) }
                }
            }
            CLOSED -> {
                val attempt = pending.remove(id) ?: return
                val connection = event.read("getConnection") ?: return
                if (connection.hasReply() && identify(connection) == attempt) {
                    RouteLogs.buffer.record(attempt.network, attempt.route, clock)
                }
            }
            else -> pending.remove(id)
        }
    }

    private fun identify(connection: Any): Pending? {
        val network = connection.read("getNetwork") as? String ?: return null
        val type = connection.read("getOutboundType") as? String ?: return null
        val tag = connection.read("getOutbound") as? String ?: return null
        val kind = classifyRoute(network, type)?.first ?: return null
        return Pending(kind, catalog.resolve(tag, type) ?: return null)
    }

    private fun Any.hasReply(): Boolean = (read("getDownlinkTotal") as? Long ?: 0L) > 0

    private fun Any.read(getter: String): Any? = javaClass.getMethod(getter).invoke(this)

    private companion object {
        const val NEW = 0
        const val UPDATE = 1
        const val CLOSED = 2
        const val MAX_PENDING = 1024
    }
}
