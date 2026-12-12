package ru.ozero.engineurnetwork

import com.bringyour.sdk.AccountWallet
import com.bringyour.sdk.AccountWalletsList
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.Id
import com.bringyour.sdk.NetworkSpaceManager
import com.bringyour.sdk.Sdk
import com.bringyour.sdk.WalletViewController
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

internal class UrnetworkBridgeRegistrationEdgeTest : UrnetworkBridgeFixture() {
    @Test
    fun `a rejected payout update leaves routing active and releases the subscription`() = session {
        val wallet = WalletViewController()
        val attempted = CompletableDeferred<Id>()
        val target = Id()
        wallet.wallets = AccountWalletsList(AccountWallet("target", target))
        wallet.onFetch = { wallet.listener!!.accountWalletsChanged() }
        wallet.onUpdate = {
            attempted.complete(it)
            error("update unavailable")
        }
        space.deviceFactory = { DeviceLocal(networkSpace = space).apply { walletController = wallet } }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, bridge.start("target", "", "", "session"))
        assertSame(target, withContext(Dispatchers.IO) { withTimeout(5_000) { attempted.await() } })
        assertNull(wallet.listener)
        assertEquals(1, wallet.releases)
        assertTrue(bridge.isRunning())
        bridge.connectBestAvailable()
        assertEquals(1, controller.bestAttempts)
        bridge.stop()
        assertNull(wallet.unpaidListener)
    }

    @Test
    fun `an existing space still starts when restoring its active designation fails`() = session {
        UrnetworkRuntime.release()
        val manager = spyk(NetworkSpaceManager())
        every { manager.getNetworkSpace(any()) } returns space
        every { manager.updateNetworkSpace(any(), any()) } returns space
        every { manager.activeNetworkSpace = space } throws IllegalStateException("activation failed")
        mockkStatic(Sdk::class) {
            every { Sdk.newNetworkSpaceManager(any()) } returns manager
            assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
            verify(exactly = 1) { manager.activeNetworkSpace = space }
            assertSame(space, UrnetworkRuntime.space())
            assertTrue(bridge.isRunning())
            bridge.stop()
            assertNull(UrnetworkRuntime.space())
            verify(exactly = 1) { manager.activeNetworkSpace = null }
        }
    }
}
