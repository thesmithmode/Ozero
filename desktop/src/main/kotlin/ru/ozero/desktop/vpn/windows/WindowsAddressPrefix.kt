package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.vpn.routing.RouteInputs

internal fun windowsAddressMatchesPrefix(addressBytes: ByteArray, prefix: String): Boolean {
    val network = RouteInputs.network(prefix)
    if (network.address.family != if (addressBytes.size == 4) 4 else 6) return false
    val networkBytes = java.net.InetAddress.getByName(network.address.literal).address
    val prefixLength = network.prefix.substringAfter('/').toInt()
    val wholeBytes = prefixLength / Byte.SIZE_BITS
    val remainingBits = prefixLength % Byte.SIZE_BITS
    for (index in 0 until wholeBytes) {
        if (addressBytes[index] != networkBytes[index]) return false
    }
    if (remainingBits == 0) return true
    val mask = (0xFF shl (Byte.SIZE_BITS - remainingBits)) and 0xFF
    return (addressBytes[wholeBytes].toInt() and mask) == (networkBytes[wholeBytes].toInt() and mask)
}
