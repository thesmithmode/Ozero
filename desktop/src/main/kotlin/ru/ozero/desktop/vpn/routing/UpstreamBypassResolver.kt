package ru.ozero.desktop.vpn.routing

import java.net.IDN
import java.net.InetAddress
import java.util.Locale

private val defaultUpstreamLookup = DnsOverHttpsUpstreamResolver()::lookup

class UpstreamBypassResolver(
    private val lookup: (String) -> Array<InetAddress> = defaultUpstreamLookup,
) {
    fun resolve(hostnames: List<String>): List<String> {
        require(hostnames.isNotEmpty()) { "At least one explicit upstream hostname or IP is required" }
        val normalizedHosts = hostnames.map(::normalizeHost).toSortedSet()
        val bypassRoutes = sortedSetOf<String>()

        normalizedHosts.forEach { host ->
            val numericAddress = parseNumericAddress(host)
            if (numericAddress != null) {
                addRoute(bypassRoutes, numericAddress)
            } else {
                val addresses = lookupHostname(host)
                if (addresses.isEmpty()) {
                    throw RouteConfigurationException("DNS returned no addresses for an upstream hostname")
                }

                addresses.forEach { address ->
                    val ip = try {
                        RouteInputs.ip(address.hostAddress)
                    } catch (failure: Exception) {
                        throw RouteConfigurationException("DNS returned a non-numeric upstream address", failure)
                    }
                    addRoute(bypassRoutes, ip)
                }
            }
        }

        return bypassRoutes.toList()
    }

    private fun lookupHostname(hostname: String): Array<InetAddress> = try {
        lookup(hostname)
    } catch (failure: Exception) {
        throw RouteConfigurationException("Could not resolve an explicit upstream hostname", failure)
    }

    private fun normalizeHost(host: String): String {
        require(host.isNotBlank() && host.none(Char::isWhitespace)) {
            "Upstream hostname or IP must not contain whitespace"
        }
        require(host.none { it in "/\\?#@[]" }) {
            "Upstream endpoint must be a hostname or numeric IP without URL components"
        }
        if (host.count { it == ':' } == 1 && host.substringAfter(':').all(Char::isDigit)) {
            throw IllegalArgumentException("Upstream endpoint must not include a port")
        }
        if (host.contains(':') || host.all { it.isDigit() || it == '.' }) return host

        val absolute = host.endsWith('.')
        val domain = if (absolute) host.dropLast(1) else host
        require(domain.isNotEmpty()) { "Upstream hostname must not be empty" }
        val ascii = try {
            IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid upstream hostname", failure)
        }.lowercase(Locale.ROOT)
        val labels = ascii.split('.')
        require(ascii.length <= MAX_HOSTNAME_LENGTH && labels.all(::isValidLabel)) {
            "Invalid upstream hostname"
        }
        return ascii + if (absolute) "." else ""
    }

    private fun isValidLabel(label: String): Boolean =
        label.length in 1..MAX_LABEL_LENGTH &&
            label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' }

    private fun parseNumericAddress(host: String): IpAddress? = when {
        host.contains(':') -> RouteInputs.ip(host)
        host.all { it.isDigit() || it == '.' } -> RouteInputs.ip(host)
        else -> null
    }

    private fun addRoute(routes: MutableSet<String>, address: IpAddress) {
        routes += "${address.literal}/${address.prefixBits}"
        require(routes.size <= RoutePlan.MAX_PLAN_ENTRIES) {
            "Resolved upstream endpoints exceed the route plan limit"
        }
    }

    private companion object {
        const val MAX_HOSTNAME_LENGTH = 253
        const val MAX_LABEL_LENGTH = 63
    }
}
