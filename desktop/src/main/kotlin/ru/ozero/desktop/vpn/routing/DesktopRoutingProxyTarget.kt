package ru.ozero.desktop.vpn.routing

import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.linux.validateLinuxHelperLeaseId

class DesktopRoutingProxyTarget private constructor(
    private val session: ProxyEngineSession,
    private val host: String,
    val engineId: String,
    private val hostsToBypass: List<String>,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val singboxOutbound = DesktopRoutingEngineOutbound(OUTBOUND_TAG)

    internal val linuxByeDpiLeaseId: String? get() = session.linuxByeDpiLeaseId

    val outbound: DesktopRoutingEngineOutbound
        get() {
            requireActive()
            return singboxOutbound
        }

    val upstreamHosts: List<String>
        get() {
            requireActive()
            return hostsToBypass
        }

    val endpointHost: String
        get() {
            requireActive()
            return host
        }

    val endpointPort: Int
        get() {
            requireActive()
            return session.port
        }

    fun singboxOutboundJson(): String {
        requireActive()
        return JSONObject()
            .put("type", "socks")
            .put("tag", OUTBOUND_TAG)
            .put("server", host)
            .put("server_port", session.port)
            .apply {
                session.socksCredentials?.let { credentials ->
                    put("version", "5")
                    put("username", credentials.username)
                    put("password", credentials.password)
                }
            }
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

        fun fromRunningSession(
            session: ProxyEngineSession,
            engineId: String,
            upstreamHosts: List<String>,
        ): DesktopRoutingProxyTarget {
            check(session.isAlive()) { "Desktop routing proxy session is not active" }
            require(DesktopRoutingPolicyJson.isRoutingIdentifier(engineId)) {
                "Desktop routing engine identifier is invalid"
            }
            val host = normalizeLoopbackHost(session.host)
            val protected = if (engineId == "byedpi") {
                require(upstreamHosts.isEmpty() && isMarkedStandaloneByeDpi(engineId, session.linuxByeDpiLeaseId)) {
                    "Standalone ByeDPI policy target requires its exact marked Linux process lease."
                }
                emptyList()
            } else {
                normalizeUpstreamHosts(upstreamHosts)
            }
            return DesktopRoutingProxyTarget(session, host, engineId, protected)
        }

        private fun normalizeUpstreamHosts(hosts: List<String>): List<String> {
            require(hosts.size in 1..MAX_UPSTREAM_HOSTS) {
                "Desktop routing requires a bounded non-empty list of engine upstream hosts"
            }
            val normalized = hosts.map(::normalizeExternalUpstreamHost).distinct()
            require(normalized.size == hosts.size) { "Desktop routing upstream hosts must be unique" }
            return normalized
        }

        private fun normalizeExternalUpstreamHost(value: String): String {
            require(value.isNotBlank() && value == value.trim() && value.length <= RoutingHostname.MAX_LENGTH) {
                "Desktop routing upstream host is invalid"
            }
            require(value.none { it.isWhitespace() || it.isISOControl() || it in "/\\?#@[]%" }) {
                "Desktop routing upstream host is invalid"
            }

            if (RoutingHostname.isNumericCandidate(value)) {
                val address = try {
                    RouteInputs.ip(value)
                } catch (_: IllegalArgumentException) {
                    throw IllegalArgumentException("Desktop routing upstream IP address is invalid")
                }
                require(!isLocalAddress(value, address.family)) {
                    "Desktop routing upstream address must not be loopback or link-local"
                }
                return address.literal
            }

            val domain = value.removeSuffix(".")
            require(domain.isNotEmpty()) { "Desktop routing upstream hostname is invalid" }
            val ascii = try {
                IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Desktop routing upstream hostname is invalid")
            }
            require(
                RoutingHostname.isValidAscii(ascii) &&
                    '.' in ascii &&
                    !RoutingHostname.isNumericCandidate(ascii)
            ) { "Desktop routing upstream hostname is invalid" }
            require(ascii != "localhost" && !ascii.endsWith(".localhost") && !ascii.endsWith(".local")) {
                "Desktop routing upstream hostname must be external"
            }
            return ascii
        }

        private fun isLocalAddress(value: String, family: Int): Boolean = when (family) {
            4 -> {
                val octets = value.split('.').map(String::toInt)
                octets.first() == 0 ||
                    octets.first() == 127 ||
                    (octets[0] == 169 && octets[1] == 254) ||
                    octets.first() >= 224
            }
            6 -> {
                val address = InetAddress.getByName(value) as? Inet6Address
                address == null ||
                    address.isAnyLocalAddress ||
                    address.isLoopbackAddress ||
                    address.isLinkLocalAddress ||
                    address.isMulticastAddress
            }
            else -> true
        }

        private fun normalizeLoopbackHost(value: String): String {
            require(value == value.trim() && value.none(Char::isWhitespace)) {
                "Desktop routing SOCKS host must be a loopback literal"
            }
            if (value.equals("localhost", ignoreCase = true)) return "127.0.0.1"
            if (value == "::1") return value

            val octets = value.split('.')
            require(
                octets.size == 4 &&
                    octets.all { octet ->
                        octet.matches(Regex("0|[1-9][0-9]{0,2}")) && octet.toIntOrNull()?.let { it in 0..255 } == true
                    } &&
                    octets.first() == "127"
            ) {
                "Desktop routing SOCKS host must be in the IPv4 or IPv6 loopback range"
            }
            return octets.joinToString(".")
        }

        private const val MAX_UPSTREAM_HOSTS = 128
    }
}

/** Only a canonical marked Linux ByeDPI lease can own arbitrary numeric egress without host bypass routes. */
internal fun isMarkedStandaloneByeDpi(engineId: String, leaseId: String?): Boolean =
    engineId == "byedpi" &&
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
        leaseId != null &&
        runCatching { validateLinuxHelperLeaseId(leaseId) }.isSuccess
