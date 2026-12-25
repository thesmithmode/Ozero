package ru.ozero.engineurnetwork

import android.app.Application
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.NetworkSpace
import com.bringyour.sdk.Sub
import com.bringyour.sdk.WalletViewController
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.verify
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkBridgeRestartTest {
    private val app = mockk<Application>(relaxed = true) {
        every { filesDir } returns File(".")
    }
    private val store = InMemoryUrnetworkConfigStore()
    private val bridge = RealUrnetworkSdkBridge(app, configStore = store)

    private fun session(block: suspend (NetworkSpace) -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            block(UrnetworkRuntime.ensure(app))
        } finally {
            try {
                bridge.stop()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private suspend fun start() = bridge.start("", "", "", "session")

    @Test
    fun `queued wallet setup cannot open a previous generation after stop and restart`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val previousWallet = WalletViewController()
        val newWallet = WalletViewController()
        try {
            withContext(Dispatchers.Main) {
                val firstSpace = UrnetworkRuntime.ensure(app)
                val first = spyk(DeviceLocal(networkSpace = firstSpace).apply { walletController = previousWallet })
                firstSpace.deviceFactory = { first }
                assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
                // Remain on the same Main turn; the wallet job is queued but
                // has not entered the SDK.
                verify(exactly = 0) { first.openWalletViewController() }
                bridge.stop()
                verify(exactly = 0) { first.openWalletViewController() }
                assertEquals(1, first.closeCount)
                val nextSpace = UrnetworkRuntime.ensure(app)
                val replacement = spyk(DeviceLocal(networkSpace = nextSpace).apply { walletController = newWallet })
                nextSpace.deviceFactory = { replacement }
                assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
            }
            runCurrent()
            assertEquals(0, previousWallet.starts)
            assertNull(previousWallet.unpaidListener)
            assertEquals(1, newWallet.starts)
            assertEquals(1, newWallet.statsRequests)
            bridge.stop()
            assertNull(newWallet.unpaidListener)
        } finally {
            try {
                bridge.stop()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun `stop retires pending payout listener before closing its wallet controller`() = session { space ->
        val entered = CompletableDeferred<Unit>()
        val wallet = spyk(WalletViewController())
        var closedAfterListener = false
        wallet.onFetch = { entered.complete(Unit) }
        every { wallet.close() } answers {
            closedAfterListener = wallet.listener == null && wallet.releases == 1
            callOriginal()
        }
        space.deviceFactory = { DeviceLocal(networkSpace = space).apply { walletController = wallet } }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, bridge.start("synthetic-target", "", "", "session"))
        withTimeout(5_000) { entered.await() }
        assertTrue(wallet.listener != null)
        bridge.stop()
        assertTrue(closedAfterListener)
        assertEquals(1, wallet.releases)
        assertNull(wallet.listener)
        assertNull(wallet.unpaidListener)
    }

    @Test
    fun `initialization timeout leaves the next start free to acquire the device`() = session {
        mockkObject(UrnetworkRuntime) {
            coEvery { UrnetworkRuntime.ensure(app) } coAnswers { awaitCancellation() }
            assertEquals(UrnetworkSdkBridge.StartResult.Failed("URnetwork SDK init timeout (30s)"), start())
        }
        assertFalse(bridge.isRunning())
        assertFalse(bridge.isDeviceAvailable())
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
    }

    @Test
    fun `restart after loop completion replaces stale observers even if their close throws`() = session { space ->
        val released = mutableListOf<String>()
        val first = spyk(ConnectViewController())
        every { first.addConnectionStatusListener(any()) } returns Sub {
            released += "status"
            error("status closed")
        }
        every { first.addSelectedLocationListener(any()) } returns Sub {
            released += "location"
            error("location closed")
        }
        val active = DeviceLocal(networkSpace = space).apply { controller = first }
        space.deviceFactory = { active }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachRelayTun(42))
        checkNotNull(active.loop).close()
        assertFalse(bridge.isRunning())
        val replacement = ConnectViewController().apply { connectionStatus = "connected" }
        active.controller = replacement
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(listOf("status", "location"), released)
        assertEquals("connected", bridge.connectionStatus())
        bridge.stop()
        assertNull(replacement.locationListener)
        assertNull(replacement.statusListener)
    }

    @Test
    fun `failed wallet initialization is isolated from tunnel and device teardown`() = session { space ->
        val attempted = CompletableDeferred<Unit>()
        val wallet = spyk(WalletViewController().apply { failClose = true })
        every { wallet.fetchTransferStats() } answers {
            attempted.complete(Unit)
            error("statistics unavailable")
        }
        val active = DeviceLocal(networkSpace = space).apply { walletController = wallet }
        space.deviceFactory = { active }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        withContext(Dispatchers.IO) { withTimeout(5000L) { attempted.await() } }
        assertTrue(bridge.isRunning())
        bridge.stop()
        assertEquals(1, active.closeCount)
        assertNull(wallet.unpaidListener)
    }

    @Test
    fun `credential refresh race persists the latest token after an interrupted write`() = session { space ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by store {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                if (entered.complete(Unit)) {
                    release.await()
                    error("storage unavailable")
                }
                store.update(transform)
            }
        }
        val current = RealUrnetworkSdkBridge(app, configStore = delayed)
        try {
            assertEquals(UrnetworkSdkBridge.StartResult.Success, current.start("", "", "", "original"))
            val listener = checkNotNull(space.device?.refreshListener)
            withContext(Dispatchers.IO) {
                withTimeout(5000L) {
                    listener.jwtRefreshed("interrupted")
                    entered.await()
                    listener.jwtRefreshed("superseded")
                    listener.jwtRefreshed("latest")
                    release.complete(Unit)
                    store.byClientJwt().first { it == "latest" }
                }
            }
            assertEquals("latest", store.snapshot.byClientJwt)
        } finally {
            release.complete(Unit)
            current.stop()
        }
    }
}
