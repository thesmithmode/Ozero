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
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || protocol !in setOf(6, 17)) return emptyList()
    if (sourcePort !in 0..65535 || destinationPort !in 0..65535) return emptyList()
    return try {
        val source = InetSocketAddress(InetAddresses.parseNumericAddress(sourceAddress), sourcePort)
        val destination = InetSocketAddress(InetAddresses.parseNumericAddress(destinationAddress), destinationPort)
        val uid = connectivity.getConnectionOwnerUid(protocol, source, destination)
        if (uid < 0) emptyList() else context.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
    } catch (_: RuntimeException) {
        emptyList()
    }
}
