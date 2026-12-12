package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.urnetwork.RealUrnetworkBalanceRepository
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkSdkBridge.SubscriptionBalanceSnapshot
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkBalanceReconnectTest {
    private val initial = SubscriptionBalanceSnapshot(
        balanceBytes = 40,
        pendingBytes = 0,
        startBalanceBytes = 50,
        usedBytes = 10,
        plan = null,
        store = null,
    )
    private var calls = 0
    private val bridge = object : UrnetworkSdkBridge by FakeUrnetworkBridge() {
        override suspend fun fetchSubscriptionBalance(): SubscriptionBalanceSnapshot = when (++calls) {
            1 -> initial
            2 -> awaitCancellation()
            else -> initial.copy(balanceBytes = 30)
        }

        override suspend fun fetchNetworkReliability(): Double? = if (calls == 1) 0.25 else null
        override suspend fun fetchReferralCount(): Long? = if (calls == 1) 3L else null
    }
    private val repository = RealUrnetworkBalanceRepository(bridge, fetchTimeoutMs = 500)

    @Test
    fun closingScreenDuringRefreshClearsLoadingAndPreservesLastSnapshot() = runTest {
        repository.refresh()
        val previous = repository.state.value
        val active = launch { repository.refresh() }
        runCurrent()
        assertTrue(repository.state.value.isLoading)
        active.cancelAndJoin()
        assertEquals(previous, repository.state.value)
        repository.refresh()
        assertEquals(30L, repository.state.value.snapshot?.balanceBytes)
        assertFalse(repository.state.value.isLoading)
    }

    @Test
    fun timeoutKeepsLastKnownValuesUntilNextSuccessfulRefresh() = runTest {
        repository.refresh()
        val active = launch { repository.refresh() }
        advanceTimeBy(500)
        active.join()
        val timeout = repository.state.value
        assertEquals("balance fetch timeout (500ms)", timeout.lastError)
        assertEquals(initial, timeout.snapshot)
        assertEquals(0.25, timeout.meanReliabilityWeight)
        assertEquals(3L, timeout.totalReferrals)
        assertFalse(timeout.isLoading)
        repository.refresh()
        assertNull(repository.state.value.lastError)
        assertEquals(30L, repository.state.value.snapshot?.balanceBytes)
    }
}
