package ru.ozero.app.di

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import ru.ozero.enginesingbox.SingboxNetworkSnapshot

internal class SingboxPhysicalNetworkTracker(private val connectivity: ConnectivityManager) {
    private val lock = Any()
    private val validated = mutableSetOf<Network>()
    private var generation = 0L

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // The first synchronous snapshot can precede Android's initial callback.
            synchronized(lock) {
                if (network !in validated) generation++
            }
        }

        override fun onLost(network: Network) = update(network, false)

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            update(network, capabilities.isValidatedPhysical())
        }
    }
    private val registered = runCatching {
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build(),
            callback,
        )
    }.isSuccess

    private fun update(network: Network, eligible: Boolean) {
        synchronized(lock) {
            val changed = if (eligible) validated.add(network) else validated.remove(network)
            if (changed) generation++
        }
    }

    fun snapshot(): SingboxNetworkSnapshot {
        if (!registered) return SingboxNetworkSnapshot(null, 0)
        val before = synchronized(lock) { generation }
        // Keep binder calls outside the lock. A concurrent transition invalidates this entire read.
        val observed = runCatching {
            connectivity.allNetworks.filterTo(mutableSetOf()) { network ->
                val caps = connectivity.getNetworkCapabilities(network) ?: return@runCatching emptySet<Network>()
                caps.isValidatedPhysical()
            }
        }.getOrDefault(emptySet())
        return synchronized(lock) {
            if (generation != before) return@synchronized SingboxNetworkSnapshot(null, generation)
            if (validated != observed) {
                validated.clear()
                validated.addAll(observed)
                generation++
            }
            SingboxNetworkSnapshot(validated.singleOrNull(), generation)
        }
    }

    private fun NetworkCapabilities.isValidatedPhysical(): Boolean =
        !hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
