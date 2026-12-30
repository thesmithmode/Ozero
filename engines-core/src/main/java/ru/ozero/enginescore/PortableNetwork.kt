package ru.ozero.enginescore

object PortableNetwork {
    const val MAX_DNS_SERVERS = 8
    private val IPV4_OCTET = Regex("0|[1-9][0-9]{0,2}")

    fun parseIpv4(value: String): List<Int>? {
        if (value.count { it == '.' } != 3) return null
        return value.split('.').map { octet ->
            if (!IPV4_OCTET.matches(octet)) return null
            octet.toInt().takeIf { it <= 255 } ?: return null
        }
    }
}
