package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import ru.ozero.app.ui.settings.engines.SharedTrafficDay
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.settings.UrnetworkDesktopTrafficHistory

@Composable
internal fun DesktopAppState.UrnetworkServicesEffect(
    connected: Boolean,
    query: String,
    history: UrnetworkDesktopTrafficHistory,
    services: androidx.compose.runtime.MutableState<UrnetworkDesktopServices?>,
    dailyBytes: androidx.compose.runtime.MutableState<List<SharedTrafficDay>>,
    recorded: androidx.compose.runtime.MutableState<Pair<java.time.LocalDate, Long>?>,
) {
    LaunchedEffect(connected, query) {
        services.value = if (connected) {
            services.value?.copy(
                locations = emptyList(),
                locationLoad = ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad.LOADING,
            )
        } else {
            null
        }
        if (connected) {
            delay(250)
            while (true) {
                val snapshot = withContext(Dispatchers.IO) { urNetworkConnection.serviceSnapshot(query) }
                services.value = snapshot
                val traffic = snapshot?.sharedTraffic
                val today = java.time.LocalDate.now()
                if (traffic != null && !traffic.stale && (today to traffic.unpaidBytes) != recorded.value) {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching {
                            history.record(traffic.unpaidBytes, today)
                            history.load(today)
                        }.getOrNull()
                    }
                    if (saved != null) {
                        dailyBytes.value = saved
                        recorded.value = today to traffic.unpaidBytes
                    }
                }
                delay(1_000)
            }
        }
    }
}
