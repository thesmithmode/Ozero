package ru.ozero.engineurnetwork

import com.bringyour.sdk.AccountPoint
import com.bringyour.sdk.AccountPointsList
import com.bringyour.sdk.AccountPointsResult
import com.bringyour.sdk.AccountWallet
import com.bringyour.sdk.AccountWalletsList
import com.bringyour.sdk.Api
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.GetNetworkReferralCodeResult
import com.bringyour.sdk.GetNetworkReliabilityResult
import com.bringyour.sdk.Id
import com.bringyour.sdk.ReliabilityWindow
import com.bringyour.sdk.WalletViewController
import io.mockk.every
import io.mockk.spyk
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class UrnetworkSdkAccountingFailureTest {
    private val api = Api()
    private val device = DeviceLocal(readApi = { api })
    private val metrics = UrnetworkApiHelper(AtomicReference(device), AtomicBoolean(true))
    private val failure = IllegalStateException("SDK handle expired")

    @Test
    fun `unreadable points do not discard later entries or misclassify unknown events`() = runTest {
        val missingAmount = spyk(AccountPoint("PAYOUT", 12_000_000L))
        val missingKind = spyk(AccountPoint("PAYOUT", 3_000_000L))
        every { missingAmount.pointValue } throws failure
        every { missingKind.event } throws failure
        val valid = AccountPoint("PAYOUT_RELIABILITY", 4_000_000L)
        val rows = spyk(AccountPointsList(null, missingAmount, missingKind, valid))
        every { rows.get(0) } throws failure
        api.points = { it.result(AccountPointsResult(rows), null) }
        assertEquals(
            UrnetworkSdkBridge.AccountPointsSnapshot(7.0, 0.0, 0.0, 4.0, 0.0),
            metrics.fetchAccountPoints(),
        )
        every { rows.len() } throws failure
        assertEquals(UrnetworkSdkBridge.AccountPointsSnapshot(0.0, 0.0, 0.0, 0.0, 0.0), metrics.fetchAccountPoints())
    }

    @Test
    fun `released statistics handles leave reliability and referrals unknown`() = runTest {
        val window = spyk(ReliabilityWindow(0.75))
        val referrals = spyk(GetNetworkReferralCodeResult(4))
        every { window.meanReliabilityWeight } throws failure
        every { referrals.totalReferrals } throws failure
        api.reliability = { it.result(GetNetworkReliabilityResult(window), null) }
        api.referrals = { it.result(referrals, null) }
        assertNull(metrics.fetchNetworkReliability())
        assertNull(metrics.fetchReferralCount())
    }

    @Test
    fun `wallet scan skips released rows and never binds an unreadable identifier`() = runTest {
        val controller = WalletViewController()
        val wallet = spyk(AccountWallet("other", Id()))
        val owner = Id()
        val match = spyk(AccountWallet("target", owner))
        val rows = spyk(AccountWalletsList(null, wallet, match))
        every { rows.get(0) } throws failure
        every { wallet.walletAddress } throws failure
        val updates = mutableListOf<Id>()
        controller.wallets = rows
        controller.onUpdate = { updates += it }
        val setup = UrnetworkPayoutWalletSetup()
        assertTrue(setup.configure(controller, "target"))
        assertSame(owner, updates.single())
        every { match.walletId } throws failure
        assertFalse(setup.configure(controller, "target"))
        every { rows.len() } throws failure
        assertFalse(setup.configure(controller, "target"))
        val released = spyk(controller)
        every { released.wallets } throws failure
        assertFalse(setup.configure(released, "target"))
        assertNull(released.listener)
        assertEquals(1, updates.size)
    }
}
