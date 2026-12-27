package ru.ozero.singboxfmt

class EnterpriseVpnBean : ManualProfileBean() {
    var protocol: String = ""
    var serverName: String = ""
    var username: String = ""
    var password: String = ""
    var healthCheckUrl: String = ""

    fun isValid(): Boolean =
        (protocol == "ikev2" || protocol == "openconnect") &&
            serverPort in 1..65535 &&
            serverAddress.isVpnGateway() &&
            serverName.isCertificateName() &&
            hasRequiredOutboundCredentials() &&
            username.isLiteral(256) &&
            password.isLiteral(2048) &&
            name.isLiteral(128) &&
            (healthCheckUrl.isEmpty() || healthCheckUrl.isInternalHealthCheckUrl())
}

private val dnsLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")

private fun String.isCertificateName(): Boolean =
    length <= 253 &&
        '.' in this &&
        substringAfterLast('.').any(Char::isLetter) &&
        split('.').all(dnsLabel::matches)

private fun String.isLiteral(limit: Int): Boolean =
    length <= limit && none(Char::isISOControl) && toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == this

// The OS excludes this one address from the tunnel. Never resolve a supplied hostname for that exclusion.
private fun String.isVpnGateway(): Boolean {
    if (length !in 7..15) return false
    val octets = split('.').map { part ->
        part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false
    }
    if (octets.size != 4) return false
    val (first, second, third) = octets
    return when (first) {
        0, 10, 127, in 224..255 -> false
        100 -> second !in 64..127
        169 -> second != 254
        172 -> second !in 16..31
        192 -> second != 168 && !(second == 0 && third == 0) && !(second == 88 && third == 99)
        198 -> second !in 18..19
        else -> true
    }
}

// A single, authenticated HTTPS response must be checked through the tunnel.
private fun String.isInternalHealthCheckUrl(): Boolean {
    val match = Regex("""https://([A-Za-z0-9.-]+)(?::([1-9][0-9]{0,4}))?/generate_204""")
        .matchEntire(this) ?: return false
    val host = match.groupValues[1]
    val port = match.groupValues[2]
    return host.length <= 253 &&
        host.split('.').all(dnsLabel::matches) &&
        (port.isEmpty() || port.toInt() in 1..65535)
}
