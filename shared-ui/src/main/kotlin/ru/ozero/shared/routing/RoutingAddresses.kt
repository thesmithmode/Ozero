package ru.ozero.shared.routing

import java.net.Inet6Address
import java.net.InetAddress

data class IpAddress(val literal: String, val family: Int, val prefixBits: Int)
data class IpNetwork(val prefix: String, val address: IpAddress)

object RoutingAddresses {
    fun addressPrefix(value: String): IpNetwork {
        require(value.isNotBlank() && value == value.trim() && '\u0000' !in value) {
            "Interface address must be numeric CIDR"
        }
        val parts = value.split('/')
        require(parts.size == 2) { "Interface address must be in CIDR notation" }
        val address = ip(parts[0])
        val bits = parts[1].toIntOrNull()
        require(bits != null && bits in 0..address.prefixBits) { "Interface address prefix length is invalid" }
        return IpNetwork("${address.literal}/$bits", address)
    }

    fun network(value: String): IpNetwork {
        require(value.isNotBlank() && value == value.trim() && '\u0000' !in value) {
            "Route must be a numeric CIDR prefix"
        }
        val parts = value.split('/')
        require(parts.size == 2) { "Route must be in CIDR notation" }
        val address = ip(parts[0])
        val prefix = parts[1].toIntOrNull()
        require(prefix != null && prefix in 0..address.prefixBits) { "Route prefix length is invalid" }
        val bytes = InetAddress.getByName(address.literal).address
        var remaining = prefix
        for (index in bytes.indices) {
            val retainedBits = remaining.coerceIn(0, Byte.SIZE_BITS)
            val mask = if (retainedBits == 0) 0 else (0xFF shl (Byte.SIZE_BITS - retainedBits)) and 0xFF
            bytes[index] = (bytes[index].toInt() and mask).toByte()
            remaining -= retainedBits
        }
        val networkAddress = canonicalAddress(bytes)
        return IpNetwork("$networkAddress/$prefix", address)
    }

    fun ip(value: String): IpAddress {
        require(value.isNotBlank() && value == value.trim() && '\u0000' !in value && '%' !in value) {
            "IP address must be a numeric literal without whitespace or zone identifiers"
        }
        val bytes: ByteArray = if (value.contains(':')) {
            val parsed = try {
                InetAddress.getByName(value)
            } catch (failure: Exception) {
                throw IllegalArgumentException("Invalid IPv6 address", failure)
            }
            require(parsed is Inet6Address) { "Expected a numeric IPv6 address" }
            parsed.address
        } else {
            val octets = value.split('.')
            require(octets.size == 4) { "Expected a numeric IPv4 or IPv6 address" }
            ByteArray(4) { index ->
                val octet = octets[index]
                require(octet.isNotEmpty() && octet.all { it in '0'..'9' }) { "Invalid IPv4 octet" }
                require(octet == "0" || !octet.startsWith('0')) { "IPv4 octets cannot have leading zeroes" }
                val number = octet.toIntOrNull()
                require(number != null && number in 0..255) { "IPv4 octet is outside 0..255" }
                number.toByte()
            }
        }
        val literal = canonicalAddress(bytes)
        return IpAddress(literal, if (bytes.size == 4) 4 else 6, bytes.size * Byte.SIZE_BITS)
    }

    private fun canonicalAddress(bytes: ByteArray): String {
        if (bytes.size == 4) return InetAddress.getByAddress(bytes).hostAddress
        val words = (0 until 8).map { index ->
            ((bytes[index * 2].toInt() and 0xff) shl 8) or (bytes[index * 2 + 1].toInt() and 0xff)
        }
        var bestStart = -1
        var bestLength = 0
        var index = 0
        while (index < words.size) {
            if (words[index] != 0) {
                index++
                continue
            }
            val start = index
            while (index < words.size && words[index] == 0) index++
            val length = index - start
            if (length >= 2 && length > bestLength) {
                bestStart = start
                bestLength = length
            }
        }
        if (bestStart < 0) return words.joinToString(":") { it.toString(16) }
        val left = words.take(bestStart).joinToString(":") { it.toString(16) }
        val right = words.drop(bestStart + bestLength).joinToString(":") { it.toString(16) }
        return "$left::$right"
    }
}
