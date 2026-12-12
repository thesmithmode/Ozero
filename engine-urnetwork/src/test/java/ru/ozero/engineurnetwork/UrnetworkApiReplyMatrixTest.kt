package ru.ozero.engineurnetwork

import com.bringyour.sdk.AccountPoint
import com.bringyour.sdk.AccountPointsList
import com.bringyour.sdk.AccountPointsResult
import com.bringyour.sdk.Api
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.GetNetworkReferralCodeResult
import com.bringyour.sdk.GetNetworkReliabilityResult
import com.bringyour.sdk.ReliabilityWindow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UrnetworkApiReplyMatrixTest {
    private val api = Api()
    private val current = AtomicReference<DeviceLocal?>(DeviceLocal(readApi = { api }))
    private val running = AtomicBoolean(true)
    private val metrics = UrnetworkApiHelper(current, running)
    private val points = AccountPointsResult(AccountPointsList(AccountPoint("payout", 3_000_000)))
    private val reliability = GetNetworkReliabilityResult(ReliabilityWindow(0.75))
    private val referrals = GetNetworkReferralCodeResult(4)

    private suspend fun assertAvailable() {
        assertEquals(3.0, metrics.fetchAccountPoints()?.payoutPoints)
        assertEquals(0.75, metrics.fetchNetworkReliability())
        assertEquals(4L, metrics.fetchReferralCount())
    }

    private suspend fun assertUnavailable() {
        assertNull(metrics.fetchAccountPoints())
        assertNull(metrics.fetchNetworkReliability())
        assertNull(metrics.fetchReferralCount())
    }

    @Test
    fun simultaneousErrorAndPayloadRejectsAllMetricsAndLateSuccessCannotReplaceFailure() = runTest {
        val error = Exception("partial response")
        for (firstError in listOf(error, null)) {
            api.points = {
                it.result(points, firstError)
                it.result(points, null)
                throw error
            }
            api.reliability = {
                it.result(reliability, firstError)
                it.result(reliability, null)
                throw error
            }
            api.referrals = {
                it.result(referrals, firstError)
                it.result(referrals, null)
                throw error
            }
            if (firstError != null) assertUnavailable() else assertAvailable()
        }
    }

    @Test
    fun detachedDeviceCallbacksCannotCompleteLaterRequestsOnReusedApi() = runTest {
        val replies = mutableListOf<() -> Unit>()
        api.points = { reply -> replies += { reply.result(points, null) } }
        api.reliability = { reply -> replies += { reply.result(reliability, null) } }
        api.referrals = { reply -> replies += { reply.result(referrals, null) } }
        val pendingPoints = async(start = CoroutineStart.UNDISPATCHED) { metrics.fetchAccountPoints() }
        val pendingReliability = async(start = CoroutineStart.UNDISPATCHED) { metrics.fetchNetworkReliability() }
        val pendingReferrals = async(start = CoroutineStart.UNDISPATCHED) { metrics.fetchReferralCount() }
        current.set(null)
        assertUnavailable()
        assertEquals(3, replies.size)
        replies.reversed().forEach { it() }
        assertNull(pendingPoints.await())
        assertNull(pendingReliability.await())
        assertNull(pendingReferrals.await())
        current.set(DeviceLocal(readApi = { api }))
        api.points = { it.result(points, null) }
        api.reliability = { it.result(reliability, null) }
        api.referrals = { it.result(referrals, null) }
        replies.forEach { it() }
        assertAvailable()
    }

    @Test
    fun temporaryApiAccessFailuresDoNotInvalidateSubsequentRequests() = runTest {
        var requests = 0
        api.points = { it.result(points, null) }
        api.reliability = { it.result(reliability, null) }
        api.referrals = { it.result(referrals, null) }
        current.set(
            DeviceLocal(
                readApi = {
                    ++requests
                    if (requests <= 3) error("detached")
                    api
                },
            ),
        )
        running.set(false)
        assertUnavailable()
        assertEquals(0, requests)
        running.set(true)
        assertUnavailable()
        assertEquals(3, requests)
        assertAvailable()
        assertEquals(6, requests)
    }
}
