package ru.ozero.desktop.engines.singbox

import ru.ozero.enginescore.RouteLogBuffer
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.SingboxRoutes

/** Correlates only the current child process's SOCKS and connection-manager messages. */
internal class DesktopSingboxRoutes(
    catalog: SingboxRoutes,
    private val buffer: RouteLogBuffer = RouteLogs.buffer,
    private val trace: SingboxRouteTrace? = null,
    private val onRouteError: (RouteNetwork, RouteOutbound) -> Unit = { _, _ -> },
) : AutoCloseable {
    private var routes: SingboxRoutes? = catalog
    private var active = false
    private val pending = linkedMapOf<String, Attempt>()

    @Synchronized
    fun start() {
        active = routes != null
    }

    @Synchronized
    override fun close() {
        active = false
        pending.clear()
        routes = null
    }

    @Synchronized
    fun accept(line: String) {
        if (!active) return
        val match = frame.matchEntire(stripSingboxColors(line)) ?: return
        val (level, id, body) = match.destructured
        when (level) {
            "INFO" -> observe(id, body)
            "DEBUG" -> finish(id, body)
            "TRACE" -> if (body.startsWith("connection: connection download closed")) {
                trace?.advance(id, SingboxRouteTrace.Stage.CLOSED)
            }
            "ERROR" -> pending.remove(id)?.let { attempt ->
                trace?.advance(id, SingboxRouteTrace.Stage.ERROR)
                val hop = attempt.completeHop() ?: return
                onRouteError(attempt.network, hop.outbound)
            }
            else -> pending.remove(id)
        }
    }

    private fun observe(id: String, body: String) {
        if (body.startsWith("inbound/")) {
            val ingress = inbound.matchEntire(body) ?: return
            pending.remove(id)
            if (pending.size >= MAX_PENDING) pending.remove(pending.keys.first())
            trace?.inbound(id)
            pending[id] = Attempt(network(ingress.groupValues[1]), buffer.generation())
        } else if (body.startsWith("outbound/")) {
            val attempt = pending[id] ?: return
            val egress = outbound.matchEntire(body)
            if (egress == null) {
                pending.remove(id)
                return
            }
            val (type, tag, packet) = egress.destructured
            val hop = routes?.resolve(tag, type)
            if (hop == null || !attempt.observe(hop, network(packet))) {
                pending.remove(id)
            } else {
                trace?.advance(id, SingboxRouteTrace.Stage.OUTBOUND)
            }
        }
    }

    private fun finish(id: String, body: String) {
        val network = when (body) {
            "connection: connection download finished" -> RouteNetwork.TCP
            "connection: packet download finished" -> RouteNetwork.UDP
            else -> {
                if (body.startsWith("connection: ") && " closed" in body) pending.remove(id)
                return
            }
        }
        val attempt = pending.remove(id) ?: return
        if (attempt.network != network) return
        val route = attempt.completeHop() ?: return
        trace?.advance(id, SingboxRouteTrace.Stage.FINISHED)
        buffer.recordIfCurrent(network, route, attempt.generation)
    }

    private class Attempt(val network: RouteNetwork, val generation: Long) {
        private val seen = linkedSetOf<SingboxRoutes.Hop>()
        private var next: SingboxRoutes.Hop? = null

        fun observe(hop: SingboxRoutes.Hop, transport: RouteNetwork): Boolean {
            if (hop in seen) return true
            if (seen.isEmpty() && transport != network) return false
            if (seen.isNotEmpty() && hop !== next) return false
            seen += hop
            next = hop.upstream
            return true
        }

        fun completeHop(): SingboxRoutes.Hop? = seen.firstOrNull()?.takeIf { next == null }
    }

    private companion object {
        const val MAX_PENDING = 1024
        val frame = Regex(
            """(INFO|DEBUG|WARN|ERROR|FATAL|TRACE)\[\d{4,}] \[(\d{1,10}) (?:\d+ms|\d+\.\d+s|\d+m\d+s)] (.+)""",
        )
        val inbound = Regex("""inbound/socks\[[^]]+]: inbound (packet )?connection(?: to .+)?""")
        val outbound = Regex(
            """outbound/([a-z0-9]+)\[([^]]+)]: outbound (?:multiplex )?(packet )?connection to .+""",
        )

        fun network(packet: String): RouteNetwork = if (packet.isEmpty()) RouteNetwork.TCP else RouteNetwork.UDP
    }
}
