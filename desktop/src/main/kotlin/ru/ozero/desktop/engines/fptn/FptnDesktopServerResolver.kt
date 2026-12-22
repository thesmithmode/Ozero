package ru.ozero.desktop.engines.fptn

import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver

/** Resolves FPTN's IPv4-only native endpoint through the pinned desktop upstream DNS resolver. */
internal class FptnDesktopServerResolver(
    private val upstreamResolver: UpstreamBypassResolver = UpstreamBypassResolver(),
) {
    fun resolveIpv4(host: String): String {
        val routes = try {
            upstreamResolver.resolve(listOf(host), ipv6Enabled = false)
        } catch (failure: RouteConfigurationException) {
            throw RouteConfigurationException(
                "Could not resolve FPTN server to a secure IPv4 upstream address",
                failure,
            )
        }
        return routes.firstOrNull { it.endsWith("/32") }
            ?.substringBefore('/')
            ?: throw RouteConfigurationException("Could not resolve FPTN server to a secure IPv4 upstream address")
    }
}
