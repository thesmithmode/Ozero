package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.app.urnetwork.UrnetworkSharedTrafficHistory
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import java.time.LocalDate
import javax.inject.Inject

@HiltViewModel
class UrnetworkSharedTrafficViewModel @Inject constructor(
    private val bridge: UrnetworkSdkBridge,
    private val history: UrnetworkSharedTrafficHistory,
) : ViewModel() {

    private val _unpaidBytes = MutableStateFlow(0L)
    val unpaidBytes: StateFlow<Long> = _unpaidBytes.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _dailyBytes = MutableStateFlow(history.loadLast30Days())
    val dailyBytes: StateFlow<List<DayBytes>> = _dailyBytes.asStateFlow()

    private val loadMutex = Mutex()
    private var lastRecordedSample: Long? = null

    init {
        viewModelScope.launch { load() }
        viewModelScope.launch {
            var loadedDate = LocalDate.now()
            while (true) {
                delay(60_000)
                val today = LocalDate.now()
                sampleCachedTraffic(today, dateChanged = today != loadedDate)
                loadedDate = today
            }
        }
    }

    fun refresh() {
        viewModelScope.launch { load() }
    }

    private suspend fun load() = loadMutex.withLock {
        _isLoading.value = true
        runCatching { bridge.fetchTransferStats() }
        val current = runCatching { bridge.unpaidByteCountSnapshot() }.getOrNull()
        val today = LocalDate.now()
        _unpaidBytes.value = current ?: 0L
        if (current != null) recordSample(current, today)
        _dailyBytes.value = history.loadLast30Days(today)
        _isLoading.value = false
    }

    private suspend fun sampleCachedTraffic(today: LocalDate, dateChanged: Boolean) = loadMutex.withLock {
        val current = if (_unpaidBytes.subscriptionCount.value > 0) {
            runCatching { bridge.unpaidByteCountSnapshot() }.getOrNull()
        } else {
            null
        }
        current?.let { _unpaidBytes.value = it }
        val updated = current?.takeUnless { it == lastRecordedSample }
        if (updated != null) recordSample(updated, today)
        if (dateChanged || updated != null) _dailyBytes.value = history.loadLast30Days(today)
    }

    private fun recordSample(current: Long, today: LocalDate) {
        if (runCatching { history.record(current, today) }.isSuccess) lastRecordedSample = current
    }
}
