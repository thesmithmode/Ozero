package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.app.urnetwork.InMemorySharedPreferences
import ru.ozero.app.urnetwork.RealUrnetworkSharedTrafficHistory
import ru.ozero.app.urnetwork.UrnetworkSharedTrafficHistory
import ru.ozero.app.urnetwork.mockUrnetworkContext
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import java.time.LocalDate
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkSharedTrafficViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var bridge: FakeBridge
    private lateinit var history: FakeHistory
    private lateinit var vm: UrnetworkSharedTrafficViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        bridge = FakeBridge()
        history = FakeHistory()
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun runViewModelTest(block: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            block()
        } finally {
            if (::vm.isInitialized) vm.viewModelScope.cancel()
        }
    }

    @Test
    fun `после init показывает unpaidByteCount из bridge`() = runViewModelTest {
        bridge.unpaidBytes = 123_456_789L
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        assertEquals(123_456_789L, vm.unpaidBytes.value)
    }

    @Test
    fun `isLoading false после загрузки`() = runViewModelTest {
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        assertEquals(false, vm.isLoading.value)
    }

    @Test
    fun `refresh вызывает fetchTransferStats повторно`() = runViewModelTest {
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        val callsBefore = bridge.fetchTransferStatsCalls
        vm.refresh()
        runCurrent()
        assertEquals(callsBefore + 1, bridge.fetchTransferStatsCalls)
    }

    @Test
    fun `polling stops when view model scope is cancelled`() = runViewModelTest {
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        val polling = requireNotNull(vm.viewModelScope.coroutineContext[Job]).children.single()
        assertTrue(polling.isActive)
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(polling.isActive)
        vm.viewModelScope.cancel()
        runCurrent()
        assertFalse(polling.isActive)
        assertTrue(polling.isCompleted)
        assertEquals(1, bridge.fetchTransferStatsCalls)
        assertEquals(1, history.recordCalls.size)
    }

    @Test
    fun `unpaidBytes 0 при старте`() = runViewModelTest {
        bridge.unpaidBytes = 0L
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        assertEquals(0L, vm.unpaidBytes.value)
    }

    @Test
    fun `unpaidBytes обновляется после refresh`() = runViewModelTest {
        bridge.unpaidBytes = 1_000_000L
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        bridge.unpaidBytes = 2_000_000L
        vm.refresh()
        runCurrent()
        assertEquals(2_000_000L, vm.unpaidBytes.value)
    }

    @Test
    fun `init записывает unpaidBytes в историю`() = runViewModelTest {
        bridge.unpaidBytes = 5_000L
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        assertTrue(history.recordCalls.isNotEmpty())
        assertEquals(5_000L, history.recordCalls.last())
    }

    @Test
    fun `dailyBytes exposes 30 day window from history`() = runViewModelTest {
        history.preset = (29 downTo 0).map { offset ->
            DayBytes(LocalDate.of(2026, 1, 1).plusDays(offset.toLong()), 100L * offset)
        }
        vm = UrnetworkSharedTrafficViewModel(bridge, history)
        runCurrent()
        assertEquals(30, vm.dailyBytes.value.size)
    }

    @Test
    fun `a missing sample does not recount persisted traffic but a real zero resets the counter`() = runViewModelTest {
        val persisted = RealUrnetworkSharedTrafficHistory(mockUrnetworkContext(InMemorySharedPreferences()))
        persisted.record(1_000L)
        bridge.hasSample = false
        vm = UrnetworkSharedTrafficViewModel(bridge, persisted)
        runCurrent()
        assertEquals(0L, vm.unpaidBytes.value)

        bridge.hasSample = true
        fun refresh(bytes: Long) {
            bridge.unpaidBytes = bytes
            vm.refresh()
            runCurrent()
        }
        refresh(1_050L)
        assertEquals(50L, vm.dailyBytes.value.sumOf { it.bytes })
        bridge.failRead = true
        refresh(0L)
        bridge.failRead = false
        refresh(1_060L)
        assertEquals(60L, vm.dailyBytes.value.sumOf { it.bytes })
        refresh(0L)
        refresh(7L)
        assertEquals(67L, vm.dailyBytes.value.sumOf { it.bytes })
    }

    @Test
    fun `late wallet sample reaches the already open chart and current total`() = runViewModelTest {
        val persisted = RealUrnetworkSharedTrafficHistory(mockUrnetworkContext(InMemorySharedPreferences()))
        persisted.record(1_000L)
        persisted.record(1_050L)
        // The existing wallet SDK callback contract can answer after fetchTransferStats returns.
        bridge.hasSample = false
        vm = UrnetworkSharedTrafficViewModel(bridge, persisted)
        var visible = observeCurrentTraffic()
        runCurrent()
        assertEquals(1, bridge.fetchTransferStatsCalls)
        assertEquals(50L, vm.dailyBytes.value.sumOf { it.bytes })
        // A legitimate new callback arrives after the page opened.
        bridge.unpaidBytes = 1_060L
        bridge.hasSample = true
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(1_060L to 60L, vm.unpaidBytes.value to vm.dailyBytes.value.sumOf { it.bytes })
        assertEquals(1, bridge.fetchTransferStatsCalls)

        visible.cancel()
        runCurrent()
        bridge.unpaidBytes = 1_070L
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1_060L to 60L, vm.unpaidBytes.value to persisted.loadLast30Days().sumOf { it.bytes })
        visible = observeCurrentTraffic()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1_070L to 70L, vm.unpaidBytes.value to vm.dailyBytes.value.sumOf { it.bytes })
        assertEquals(1, bridge.fetchTransferStatsCalls)
        visible.cancel()
    }

    @Test
    fun `cached confirmed zero and replacement samples preserve history without repeat writes or fetches`() =
        runViewModelTest {
            val persisted = RealUrnetworkSharedTrafficHistory(mockUrnetworkContext(InMemorySharedPreferences()))
            persisted.record(1_000L)
            persisted.record(1_050L)
            val recorded = mutableListOf<Long>()
            val counted = object : UrnetworkSharedTrafficHistory by persisted {
                override fun record(cumulativeUnpaidBytes: Long, today: LocalDate) {
                    recorded += cumulativeUnpaidBytes
                    persisted.record(cumulativeUnpaidBytes, today)
                }
            }
            bridge.hasSample = false
            vm = UrnetworkSharedTrafficViewModel(bridge, counted)
            observeCurrentTraffic()
            runCurrent()

            fun poll(bytes: Long?) {
                bridge.hasSample = bytes != null
                if (bytes != null) bridge.unpaidBytes = bytes
                advanceTimeBy(60_000)
                runCurrent()
            }

            poll(0L)
            poll(null)
            poll(7L)
            poll(7L)
            poll(null)
            assertEquals(7L, vm.unpaidBytes.value)
            assertEquals(57L, vm.dailyBytes.value.sumOf { it.bytes })
            poll(0L)
            poll(5L)
            assertEquals(5L to 62L, vm.unpaidBytes.value to vm.dailyBytes.value.sumOf { it.bytes })
            assertEquals(listOf(0L, 7L, 0L, 5L), recorded)
            assertEquals(1, bridge.fetchTransferStatsCalls)

            vm.refresh()
            runCurrent()
            assertEquals(2, bridge.fetchTransferStatsCalls)
            assertEquals(62L, vm.dailyBytes.value.sumOf { it.bytes })
        }

    @Test
    fun `a date change and late cached sample update the same daily window`() = runViewModelTest {
        val originalZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Etc/GMT+12"))
            val earlier = LocalDate.now()
            val persisted = RealUrnetworkSharedTrafficHistory(mockUrnetworkContext(InMemorySharedPreferences()))
            persisted.record(1_000L, earlier)
            persisted.record(1_050L, earlier)
            bridge.hasSample = false
            vm = UrnetworkSharedTrafficViewModel(bridge, persisted)
            observeCurrentTraffic()
            runCurrent()
            assertEquals(earlier, vm.dailyBytes.value.last().date)

            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
            val later = LocalDate.now()
            assertTrue(later.isAfter(earlier))
            bridge.hasSample = true
            bridge.unpaidBytes = 1_060L
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(DayBytes(later, 10L), vm.dailyBytes.value.last())
            assertEquals(50L, vm.dailyBytes.value.single { it.date == earlier }.bytes)
            assertEquals(1_060L, vm.unpaidBytes.value)

            TimeZone.setDefault(TimeZone.getTimeZone("Etc/GMT+12"))
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(DayBytes(earlier, 50L), vm.dailyBytes.value.last())
            assertEquals(60L, persisted.loadLast30Days(later).sumOf { it.bytes })
            assertEquals(1, bridge.fetchTransferStatsCalls)
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    private fun TestScope.observeCurrentTraffic(): Job =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.unpaidBytes.collect {}
        }

    private class FakeHistory : UrnetworkSharedTrafficHistory {
        val recordCalls = mutableListOf<Long>()
        var preset: List<DayBytes> = (29 downTo 0).map { offset ->
            DayBytes(LocalDate.of(2026, 1, 1).plusDays(offset.toLong()), 0L)
        }
        override fun loadLast30Days(today: LocalDate): List<DayBytes> = preset
        override fun record(cumulativeUnpaidBytes: Long, today: LocalDate) {
            recordCalls += cumulativeUnpaidBytes
        }
        override fun clear() {
            recordCalls.clear()
        }
    }

    private class FakeBridge : UrnetworkSdkBridge {
        var unpaidBytes = 0L
        var hasSample = true
        var failRead = false
        var fetchTransferStatsCalls = 0

        override suspend fun start(walletAddress: String, apiUrl: String, connectUrl: String, byClientJwt: String) =
            UrnetworkSdkBridge.StartResult.Success
        override suspend fun stop() = Unit
        override fun isRunning() = false
        override suspend fun attachTun(tunFd: Int) = UrnetworkSdkBridge.AttachResult.Success
        override fun connectTo(location: UrnetworkSdkBridge.LocationToken) = Unit
        override fun connectBestAvailable() = Unit
        override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? = null
        override fun openLocationsViewController(): com.bringyour.sdk.LocationsViewController? = null
        override fun setProvidePaused(paused: Boolean) = Unit
        override fun isProvidePaused() = false
        override fun peerCount() = 0
        override fun unpaidByteCount(): Long = unpaidBytes
        override fun unpaidByteCountSnapshot(): Long? {
            check(!failRead)
            return unpaidBytes.takeIf { hasSample }
        }
        override fun fetchTransferStats() {
            fetchTransferStatsCalls++
        }
        override suspend fun fetchSubscriptionBalance() = null
    }
}
