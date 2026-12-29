package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.app.urnetwork.UrnetworkSharedTrafficHistory
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import java.time.LocalDate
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
        override fun fetchTransferStats() {
            fetchTransferStatsCalls++
        }
        override suspend fun fetchSubscriptionBalance() = null
    }
}
