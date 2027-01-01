package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.LocalDate
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.app.urnetwork.UrnetworkSharedTrafficHistory
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkTrafficRetryAcrossDayTest {
    @Test
    fun failedSnapshotAndWritesAreRetriedAfterDayChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val originalZone = TimeZone.getDefault()
        var model: UrnetworkSharedTrafficViewModel? = null
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Etc/GMT+12"))
            val earlier = LocalDate.now()
            var sample: Long? = 100L
            var failSnapshot = false
            val bridge = mockk<UrnetworkSdkBridge>(relaxed = true)
            every { bridge.unpaidByteCountSnapshot() } answers {
                if (failSnapshot) throw IOException("snapshot")
                sample
            }
            var failuresLeft = 0
            val attempts = mutableListOf<Pair<Long, LocalDate>>()
            val saved = mutableListOf<Pair<Long, LocalDate>>()
            val history = object : UrnetworkSharedTrafficHistory {
                override fun loadLast30Days(today: LocalDate) = listOf(DayBytes(today, saved.sumOf { it.first }))
                override fun record(cumulativeUnpaidBytes: Long, today: LocalDate) {
                    attempts += cumulativeUnpaidBytes to today
                    if (failuresLeft > 0) {
                        failuresLeft--
                        throw IOException("write")
                    }
                    saved += cumulativeUnpaidBytes to today
                }
                override fun clear() = saved.clear()
            }
            val vm = UrnetworkSharedTrafficViewModel(bridge, history)
            model = vm
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.unpaidBytes.collect {} }
            runCurrent()
            assertEquals(listOf(100L to earlier), saved)

            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
            val later = LocalDate.now()
            assertTrue(later.isAfter(earlier))
            sample = 150L
            failSnapshot = true
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(100L, vm.unpaidBytes.value)
            assertEquals(later, vm.dailyBytes.value.single().date)

            failSnapshot = false
            failuresLeft = 2
            repeat(2) {
                advanceTimeBy(60_000)
                runCurrent()
            }
            assertEquals(listOf(100L to earlier), saved)
            assertEquals(150L, vm.unpaidBytes.value)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(listOf(100L to earlier, 150L to later), saved)
            assertEquals(3, attempts.count { it == (150L to later) })
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(3, attempts.count { it == (150L to later) })
        } finally {
            model?.viewModelScope?.cancel()
            TimeZone.setDefault(originalZone)
            Dispatchers.resetMain()
        }
    }
}
