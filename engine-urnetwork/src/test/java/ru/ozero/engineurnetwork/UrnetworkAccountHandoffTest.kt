package ru.ozero.engineurnetwork

import com.bringyour.sdk.AccountPoint
import com.bringyour.sdk.AccountPointsList
import com.bringyour.sdk.AccountPointsResult
import com.bringyour.sdk.Api
import com.bringyour.sdk.ContractStatus
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.GetNetworkReferralCodeResult
import com.bringyour.sdk.GetNetworkReliabilityResult
import com.bringyour.sdk.ReliabilityWindow
import com.bringyour.sdk.SubscriptionBalanceResult
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

internal class UrnetworkAccountHandoffTest : UrnetworkBridgeFixture() {
    @Test
    fun `a retired contract cannot mark a replacement premium tunnel as out of balance`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val old = device
        val late = assertNotNull(old.contractListener)
        bridge.stop()
        space = UrnetworkRuntime.ensure(app)
        space.deviceFactory = {
            DeviceLocal(networkSpace = space).apply { contractStatus = ContractStatus(false, false, true) }
        }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val depleted = ContractStatus(true, false, false)
        old.contractStatus = depleted
        late.contractStatusChanged(depleted)
        assertEquals(UrnetworkSdkBridge.ContractStatusSnapshot(false, false, true), bridge.contractStatus().value)
        device.contractStatus = depleted
        assertNotNull(device.contractListener).contractStatusChanged(depleted)
        assertEquals(UrnetworkSdkBridge.ContractStatusSnapshot(true, false, false), bridge.contractStatus().value)
    }

    @Test
    fun `account statistics issued before a handoff cannot populate the new account dashboard`() = session {
        val api = Api()
        val replies = mutableListOf<() -> Unit>()
        api.points = { callback ->
            replies += {
                callback.result(AccountPointsResult(AccountPointsList(AccountPoint("PAYOUT", 4_000_000))), null)
            }
        }
        api.reliability = { callback ->
            replies += { callback.result(GetNetworkReliabilityResult(ReliabilityWindow(0.8)), null) }
        }
        api.referrals = { callback ->
            replies += { callback.result(GetNetworkReferralCodeResult(3), null) }
        }
        space.deviceFactory = { DeviceLocal(readApi = { api }, networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        coroutineScope {
            val points = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchAccountPoints() }
            val reliability = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchNetworkReliability() }
            val referrals = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchReferralCount() }
            assertEquals(3, replies.size)
            bridge.stop()
            space = UrnetworkRuntime.ensure(app)
            assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
            replies.forEach { it() }
            assertNull(points.await())
            assertNull(reliability.await())
            assertNull(referrals.await())
        }
    }

    @Test
    fun `a balance response after a loop crash is not cached while stopped`() = session {
        val api = Api()
        lateinit var deliver: () -> Unit
        api.balance = { callback -> deliver = { callback.result(SubscriptionBalanceResult(22, 2, 50, null), null) } }
        space.deviceFactory = { DeviceLocal(readApi = { api }, networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachRelayTun(47))
        coroutineScope {
            val balance = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchSubscriptionBalance() }
            checkNotNull(device.loop).close()
            deliver()
            assertNull(balance.await())
            assertNull(bridge.fetchSubscriptionBalance())
        }
    }

    @Test
    fun `a cancelled referral request and a reply after shutdown never read released result handles`() = session {
        val api = Api()
        val row = spyk(GetNetworkReferralCodeResult(4))
        val deliveries = mutableListOf<() -> Unit>()
        api.referrals = { callback -> deliveries += { callback.result(row, null) } }
        space.deviceFactory = { DeviceLocal(readApi = { api }, networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        coroutineScope {
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchReferralCount() }
            cancelled.cancelAndJoin()
            deliveries.single()()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { bridge.fetchReferralCount() }
            bridge.stop()
            deliveries.last()()
            assertNull(waiting.await())
            verify(exactly = 0) { row.totalReferrals }
        }
    }

    @Test
    fun `detaching while the SDK reads contract flags discards the unfinished snapshot`() {
        val observer = UrnetworkContractStatusListener()
        val retired = DeviceLocal()
        observer.attach(retired)
        val depleted = spyk(ContractStatus(true, false, false))
        every { depleted.insufficientBalance } answers {
            observer.detach()
            true
        }
        retired.contractStatus = depleted
        assertNotNull(retired.contractListener).contractStatusChanged(depleted)
        assertEquals(UrnetworkSdkBridge.ContractStatusSnapshot.UNKNOWN, observer.status.value)
        assertNull(retired.contractListener)
    }
}
