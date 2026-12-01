package ru.ozero.desktop.vpn.routing

import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class DesktopRoutingProxyTarget private constructor(
    private val session: ProxyEngineSession,
    private val host: String,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val singboxOutbound = DesktopRoutingEngineOutbound(OUTBOUND_TAG)

    val outbound: DesktopRoutingEngineOutbound
        get() {
            requireActive()
            return singboxOutbound
        }

    val upstreamHosts: List<String>
        get() {
            requireActive()
            return listOf(host)
        }

    fun singboxOutboundJson(): String {
        requireActive()
        return JSONObject()
            .put("type", "socks")
            .put("tag", OUTBOUND_TAG)
            .put("server", host)
            .put("server_port", session.port)
            .toString()
    }

    override fun close() {
        closed.set(true)
    }

    private fun requireActive() {
        check(!closed.get()) { "Desktop routing proxy target is closed" }
        check(session.isAlive()) { "Desktop routing proxy session is no longer active" }
    }

    companion object {
        const val OUTBOUND_TAG = "ozero-policy-proxy"

        fun fromRunningSession(session: ProxyEngineSession): DesktopRoutingProxyTarget {
            check(session.isAlive()) { "Desktop routing proxy session is not active" }
            val host = normalizeLoopbackHost(session.host)
            return DesktopRoutingProxyTarget(session, host)
        }

        private fun normalizeLoopbackHost(value: String): String {
            require(value == value.trim() && value.none(Char::isWhitespace)) {
                "Desktop routing SOCKS host must be a loopback literal"
            }
            if (value.equals("localhost", ignoreCase = true)) return "127.0.0.1"
            if (value == "::1") return value

            val octets = value.split('.')
            require(octets.size == 4 && octets.all { octet ->
                octet.matches(Regex("0|[1-9][0-9]{0,2}")) && octet.toIntOrNull()?.let { it in 0..255 } == true
            } && octets.first() == "127") {
                "Desktop routing SOCKS host must be in the IPv4 or IPv6 loopback range"
            }
            return octets.joinToString(".")
        }
    }
}
