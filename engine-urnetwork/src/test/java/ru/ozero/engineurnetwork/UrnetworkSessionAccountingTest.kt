package ru.ozero.engineurnetwork

import com.bringyour.sdk.AccountWalletsListener
import com.bringyour.sdk.Api
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.LocationsViewController
import com.bringyour.sdk.Sub
import com.bringyour.sdk.SubscriptionBalanceCallback
import com.bringyour.sdk.SubscriptionBalanceResult
import com.bringyour.sdk.WalletViewController
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertNull

internal class UrnetworkSessionAccountingTest : UrnetworkBridgeFixture() {
    private val api = Api()
    private val fresh = UrnetworkSdkBridge.SubscriptionBalanceSnapshot(90, 2, 100, 8, null, null)

    private suspend fun startAccounting() {
        space.deviceFactory = { DeviceLocal(readApi = { api }, networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
    }

    @Test
    fun `a new session clears the previous subscription balance`() = session {
        startAccounting()
        api.balance = { it.result(SubscriptionBalanceResult(90, 2, 100, null), null) }
        assertEquals(fresh, bridge.fetchSubscriptionBalance())
        bridge.stop()
        assertEquals(fresh, bridge.fetchSubscriptionBalance())
        space = UrnetworkRuntime.ensure(app)
        startAccounting()
        api.balance = { it.result(null, Exception("offline")) }
        assertNull(bridge.fetchSubscriptionBalance())
    }

    @Test
    fun `a response from a stopped session cannot overwrite the new subscription balance`() = session {
        startAccounting()
        lateinit var delayed: SubscriptionBalanceCallback
        api.balance = { delayed = it }
        coroutineScope {
            val old = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchSubscriptionBalance() }
            bridge.stop()
            space = UrnetworkRuntime.ensure(app)
            startAccounting()
            api.balance = { it.result(SubscriptionBalanceResult(90, 2, 100, null), null) }
            assertEquals(fresh, bridge.fetchSubscriptionBalance())
            delayed.result(SubscriptionBalanceResult(2, 0, 50, null), null)
            assertNull(old.await())
            api.balance = { it.result(null, null) }
            assertEquals(fresh, bridge.fetchSubscriptionBalance())
        }
    }

    @Test
    fun `a failed overlapping refresh falls back to the most recent successful balance`() = session {
        startAccounting()
        lateinit var slow: SubscriptionBalanceCallback
        api.balance = { slow = it }
        coroutineScope {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchSubscriptionBalance() }
            api.balance = { it.result(SubscriptionBalanceResult(90, 2, 100, null), null) }
            assertEquals(fresh, bridge.fetchSubscriptionBalance())
            slow.result(null, Exception("offline"))
            assertEquals(fresh, waiting.await())
        }
    }

    @Test
    fun `an old callback resumed after the generation check cannot publish to either new sampler state`() {
        val bytes = UrnetworkUnpaidBytes()
        bytes.begin(1)
        assertTrue(bytes.record(1, 1_000))
        bytes.end()
        assertFalse(bytes.record(1, 1_010))
        assertEquals(1_000L, bytes.sample)
        bytes.begin(2)
        assertFalse(bytes.record(1, 1_020))
        assertNull(bytes.sample)
        assertTrue(bytes.record(2, 0))
        assertFalse(bytes.record(1, 1_040))
        assertEquals(0L, bytes.sample)
    }

    @Test
    fun `an unpaid byte callback retained after wallet release cannot change a replacement session`() = session {
        val initialized = CompletableDeferred<Unit>()
        val wallet = spyk(WalletViewController())
        every { wallet.fetchTransferStats() } answers { initialized.complete(Unit) }
        space.deviceFactory = { DeviceLocal(networkSpace = space).apply { walletController = wallet } }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        withContext(Dispatchers.IO) { withTimeout(5_000) { initialized.await() } }
        val delayed = assertNotNull(wallet.unpaidListener)
        assertNull(bridge.unpaidByteCountSnapshot())
        delayed.stateChanged(0)
        assertEquals(0L, bridge.unpaidByteCountSnapshot())
        delayed.stateChanged(50)
        assertEquals(50, bridge.unpaidByteCount())
        assertEquals(50L, bridge.unpaidByteCountSnapshot())
        bridge.stop()
        space = UrnetworkRuntime.ensure(app)
        startAccounting()
        delayed.stateChanged(100)
        assertEquals(0, bridge.unpaidByteCount())
        assertNull(bridge.unpaidByteCountSnapshot())
    }

    @Test
    fun `stopping a pending location search releases it and the next tunnel can resolve again`() = session {
        val previous = LocationsViewController()
        space.deviceFactory = { DeviceLocal(openLocations = { previous }, networkSpace = space) }
        bridge.setPreferredLocation(UrnetworkLocationSelection("FR", null, "Paris"))
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(21))
        assertEquals(1, previous.started)
        bridge.stop()
        space = UrnetworkRuntime.ensure(app)
        val next = LocationsViewController()
        space.deviceFactory = { DeviceLocal(openLocations = { next }, networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(22))
        assertEquals(1, next.started)
        assertEquals(1, previous.stopped)
        assertEquals(1, previous.closed)
        bridge.stop()
        assertEquals(1, next.closed)
    }

    @Test
    fun `cancelling wallet registration releases its listener and allows a second request`() = runTest {
        val wallet = WalletViewController()
        val setup = UrnetworkPayoutWalletSetup()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { setup.configure(wallet, "target") }
        val retired = assertNotNull(wallet.listener)
        pending.cancelAndJoin()
        assertNull(wallet.listener)
        assertEquals(1, wallet.releases)
        retired.accountWalletsChanged()
        assertEquals(1, wallet.releases)
        assertFalse(setup.configure(wallet, "target"))
        assertEquals(2, wallet.releases)
    }

    @Test
    fun `a wallet list delivered during registration still releases the returned subscription`() = runTest {
        val wallet = spyk(WalletViewController())
        var closed = 0
        every { wallet.addAccountWalletsListener(any()) } answers {
            firstArg<AccountWalletsListener>().accountWalletsChanged()
            Sub { closed++ }
        }
        assertFalse(UrnetworkPayoutWalletSetup().configure(wallet, "target"))
        assertEquals(2, closed)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a cancelled wallet fetch stops registration immediately and releases its listener`() = runTest {
        val wallet = WalletViewController()
        wallet.onFetch = { throw CancellationException("wallet closed") }
        val error = assertFailsWith<CancellationException> {
            UrnetworkPayoutWalletSetup().configure(wallet, "target")
        }
        assertEquals("wallet closed", error.message)
        assertEquals(1, wallet.releases)
        assertNull(wallet.listener)
        assertEquals(0L, testScheduler.currentTime)
    }
}
