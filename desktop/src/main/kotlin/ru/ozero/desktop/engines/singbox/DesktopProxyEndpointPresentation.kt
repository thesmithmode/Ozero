package ru.ozero.desktop.engines.singbox

import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

internal fun localProxyEndpointFor(target: PolicyTunTarget?): SocksEndpoint? {
    if (target == null || target.isBridge) return null
    val host = target.host?.toDisplayLoopbackHost() ?: return null
    val port = target.port ?: return null
    return try {
        SocksEndpoint(host, port)
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun String.toDisplayLoopbackHost(): String? = when {
    equals("localhost", ignoreCase = true) -> "127.0.0.1"
    contains(':') -> try {
        (InetAddress.getByName(this) as? Inet6Address)
            ?.takeIf { it.isLoopbackAddress }
            ?.let { "::1" }
    } catch (_: UnknownHostException) {
        null
    }
    else -> this
}

internal fun SocksEndpoint.displayAddress(): String =
    if (host.contains(':')) "[$host]:$port" else "$host:$port"
