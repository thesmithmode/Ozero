package ru.ozero.singboxprocess

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.os.Build
import java.net.InetSocketAddress

/** Android exposes socket ownership to the active VPN only on API 29 and newer. */
internal fun connectionOwnerPackages(
    context: Context,
    connectivity: ConnectivityManager,
    protocol: Int,
    sourceAddress: String,
    sourcePort: Int,
    destinationAddress: String,
    destinationPort: Int,
): List<String> {
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && protocol in setOf(6, 17)
    val validPorts = sourcePort in 0..65535 && destinationPort in 0..65535
    val numericAddresses = isNumericIpLiteral(sourceAddress) && isNumericIpLiteral(destinationAddress)
    if (!supported || !validPorts || !numericAddresses) return emptyList()
    return try {
        // Android's parser throws IllegalArgumentException for invalid numeric addresses.
        val sourceIp = InetAddresses.parseNumericAddress(sourceAddress)
        val destinationIp = InetAddresses.parseNumericAddress(destinationAddress)
        val source = InetSocketAddress(sourceIp, sourcePort)
        val destination = InetSocketAddress(destinationIp, destinationPort)
        val uid = connectivity.getConnectionOwnerUid(protocol, source, destination)
        if (uid < 0) emptyList() else context.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
    } catch (_: RuntimeException) {
        emptyList()
    }
}

private fun isNumericIpLiteral(address: String): Boolean {
    return if (':' in address) isNumericIpv6Literal(address) else isNumericIpv4Literal(address)
}

private fun isNumericIpv6Literal(address: String): Boolean {
    val literal = address.substringBefore('%')
    val scope = address.substringAfter('%', missingDelimiterValue = "")
    val validScope = if ('%' in address) {
        scope.isNotEmpty() && scope.all { it.isLetterOrDigit() || it in "_.-" }
    } else {
        true
    }
    return validScope && literal.all { it in "0123456789abcdefABCDEF:." }
}

private fun isNumericIpv4Literal(address: String): Boolean {
    val parts = address.split('.')
    return parts.size == 4 && parts.all { part ->
        isIpv4Octet(part)
    }
}

private fun isIpv4Octet(part: String): Boolean =
    part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toInt() <= 255
