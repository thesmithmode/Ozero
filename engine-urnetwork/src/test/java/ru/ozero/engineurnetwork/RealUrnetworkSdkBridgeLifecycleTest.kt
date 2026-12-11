package ru.ozero.engineurnetwork

import android.app.Application
import com.bringyour.sdk.AccountPoint
import com.bringyour.sdk.AccountPointsList
import com.bringyour.sdk.AccountPointsResult
import com.bringyour.sdk.Api
import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ContractStatus
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.GetNetworkReferralCodeResult
import com.bringyour.sdk.GetNetworkReliabilityResult
import com.bringyour.sdk.LocalState
import com.bringyour.sdk.NetworkSpace
import com.bringyour.sdk.ReliabilityWindow
import com.bringyour.sdk.Subscription
import com.bringyour.sdk.SubscriptionBalanceResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RealUrnetworkSdkBridgeLifecycleTest {
    private val deaths = mutableListOf<String>()
    private val app = mockk<Application>(relaxed = true) {
        every { filesDir } returns File(".")
    }
    private val config = InMemoryUrnetworkConfigStore()
    private val bridge = RealUrnetworkSdkBridge(app, onIoLoopDied = { deaths += it }, configStore = config)
    private val device get() = checkNotNull(space.device)
    private val controller get() = checkNotNull(device.controller)
    private val local get() = checkNotNull(space.asyncLocalState.localState)
    private lateinit var space: NetworkSpace

    private fun session(block: suspend () -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            space = UrnetworkRuntime.ensure(app)
            block()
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
    fun `browse promotes one device to a running session and closes all subscriptions once`() = session {
        assertTrue(bridge.initDeviceForLocations("session", ""))
        val original = device
        val cv = controller
        assertTrue(bridge.isDeviceAvailable())
        assertFalse(bridge.isRunning())
        assertTrue(bridge.initDeviceForLocations("session", ""))
        assertTrue(original.providePaused)
        assertEquals("session", local.byClientJwt)
        assertNotNull(local.provideSecretKeys)
        assertNull(original.keysListener)
        assertNotNull(original.refreshListener)
        assertTrue(assertNotNull(local.connectLocation?.connectLocationId).bestAvailable)

        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertSame(original, device)
        assertNotNull(cv.locationListener)
        assertNotNull(cv.statusListener)
        assertNotNull(original.contractListener)
        cv.failDisconnect = true
        bridge.stop()
        bridge.stop()

        assertFalse(bridge.isDeviceAvailable())
        assertFalse(bridge.isRunning())
        assertNull(original.refreshListener)
        assertNull(original.contractListener)
        assertNull(cv.locationListener)
        assertNull(cv.statusListener)
        assertTrue(cv.closed)
        assertEquals(1, original.closeCount)
        assertNull(UrnetworkRuntime.space())
        assertNull(UrnetworkRuntime.manager())
    }

    @Test
    fun `credential callback persists a changed session and unregisters at shutdown`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val listener = assertNotNull(device.refreshListener)
        listener.jwtRefreshed(" ")
        listener.jwtRefreshed("session")
        assertNull(config.snapshot.byClientJwt)

        listener.jwtRefreshed("renewed")
        withContext(Dispatchers.IO) {
            withTimeout(5_000) { config.byClientJwt().first { it == "renewed" } }
        }
        bridge.stop()
        assertNull(device.refreshListener)
        assertEquals("renewed", config.snapshot.byClientJwt)
    }

    @Test
    fun `contract and connection callbacks reflect current SDK state and reset after stop`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val listener = assertNotNull(device.contractListener)
        for (flags in 0..7) {
            val status = ContractStatus(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0)
            device.contractStatus = status
            listener.contractStatusChanged(status)
            assertEquals(
                UrnetworkSdkBridge.ContractStatusSnapshot(status.insufficientBalance, status.noPermission, status.premium),
                bridge.contractStatus().value,
            )
        }
        controller.connectionStatus = "connected"
        controller.grid.windowCurrentSize = 4
        device.windowStatus.providerStateAdded = 7L
        assertNotNull(controller.statusListener).connectionStatusChanged()
        assertEquals("connected", bridge.connectionStatus())
        assertEquals(4, bridge.peerCount())
        assertEquals(UrnetworkSdkBridge.RuntimeSnapshot("connected", 4, 7L), bridge.runtimeSnapshot())
        controller.connectionStatus = " "
        assertNotNull(controller.statusListener).connectionStatusChanged()
        assertNull(bridge.connectionStatus())

        bridge.stop()
        assertEquals(UrnetworkSdkBridge.ContractStatusSnapshot.UNKNOWN, bridge.contractStatus().value)
        assertEquals(UrnetworkSdkBridge.RuntimeSnapshot(), bridge.runtimeSnapshot())
        assertEquals(0, bridge.peerCount())
    }

    @Test
    fun `explicit location updates device while observed location only updates storage`() = session {
        val saved = ConnectLocation().apply { name = "saved" }
        local.connectLocation = saved
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertSame(saved, device.connectLocation)
        val requested = ConnectLocation().apply {
            countryCode = " de "
            country = "Germany"
            name = "Berlin"
        }
        val token = SdkLocationToken(requested)
        controller.failConnect = true
        bridge.connectTo(token)
        bridge.connectBestAvailable()
        assertSame(saved, local.connectLocation)
        assertFalse(bridge.runtimeSnapshot().connectIssued)

        controller.failConnect = false
        bridge.connectTo(token)
        assertSame(requested, controller.requested)
        assertSame(requested, local.connectLocation)
        assertSame(requested, local.defaultLocation)
        assertSame(requested, device.connectLocation)
        assertSame(requested, device.defaultLocation)
        assertTrue(bridge.runtimeSnapshot().connectIssued)
        controller.selectedLocation = requested
        assertEquals(UrnetworkSdkBridge.LocationInfo("Germany", "DE", "Berlin"), bridge.selectedLocationInfo())
        assertSame(requested, assertIs<SdkLocationToken>(bridge.selectedLocation()).sdk)

        val listener = assertNotNull(controller.locationListener)
        val empty = ConnectLocation()
        controller.selectedLocation = empty
        listener.selectedLocationChanged(empty)
        assertSame(requested, local.connectLocation)
        val observed = ConnectLocation().apply { city = "Paris" }
        controller.selectedLocation = observed
        listener.selectedLocationChanged(observed)
        assertSame(observed, local.connectLocation)
        assertSame(observed, local.defaultLocation)
        assertSame(requested, device.connectLocation)
        observed.countryCode = "invalid"
        observed.name = "Paris"
        assertEquals(UrnetworkSdkBridge.LocationInfo("Paris", null, "Paris"), bridge.selectedLocationInfo())

        bridge.connectBestAvailable()
        assertTrue(assertNotNull(local.connectLocation?.connectLocationId).bestAvailable)
        assertSame(local.connectLocation, local.defaultLocation)
        assertSame(requested, device.defaultLocation)
    }

    @Test
    fun `provide controls are guarded before start and persist network and control modes while running`() = session {
        local.provideNetworkMode = "unsupported"
        assertTrue(bridge.initDeviceForLocations("session", ""))
        bridge.setProvidePaused(false)
        bridge.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        bridge.setProvideControlMode(UrnetworkProvideControlMode.AUTO)
        assertTrue(device.providePaused)
        assertEquals("wifi", device.provideNetworkMode)
        assertEquals("always", device.provideControlMode)
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())

        bridge.setProvidePaused(false)
        assertFalse(bridge.isProvidePaused())
        for (mode in UrnetworkProvideNetworkMode.entries) {
            bridge.setProvideNetworkMode(mode)
            assertEquals(mode.rawValue, device.provideNetworkMode)
            assertEquals(mode.rawValue, local.provideNetworkMode)
        }
        device.provideMode = 0L
        local.provideMode = 0L
        bridge.setProvideControlMode(UrnetworkProvideControlMode.AUTO)
        assertEquals("auto", local.provideControlMode)
        assertEquals("auto", device.provideControlMode)
        assertEquals(0L, device.provideMode)
        bridge.setProvideControlMode(UrnetworkProvideControlMode.ALWAYS)
        assertEquals("always", local.provideControlMode)
        assertEquals(3L, local.provideMode)
        assertEquals(3L, device.provideMode)
        assertTrue(bridge.relayDiagnostics().contains("provideControlMode=always provideNetworkMode=all"))
        bridge.setProvidePaused(true)
        assertTrue(bridge.isProvidePaused())
    }

    @Test
    fun `performance profiles use fixed or variable windows and auto direct restores defaults`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        for (type in UrnetworkWindowType.entries) {
            for (fixed in listOf(false, true)) {
                for (direct in listOf(false, true)) {
                    bridge.applyPerformanceProfile(type, fixed, direct)
                    if (type == UrnetworkWindowType.AUTO && direct) {
                        assertNull(device.performanceProfile)
                    } else {
                        val profile = assertNotNull(device.performanceProfile)
                        assertEquals(if (type == UrnetworkWindowType.SPEED) "speed" else "quality", profile.windowType)
                        assertEquals(direct, profile.allowDirect)
                        assertEquals(if (fixed) 1L else 2L, profile.windowSize.windowSizeMin)
                        assertEquals(if (fixed) 1L else 6L, profile.windowSize.windowSizeMax)
                    }
                }
            }
        }
    }

    @Test
    fun `loop failure is retryable and unexpected consumer termination reports exactly one death`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        device.failLoop = true
        assertEquals(UrnetworkSdkBridge.AttachResult.Failed("newIoLoop failed: loop unavailable"), bridge.attachTun(12))
        assertFalse(device.tunnelStarted)
        assertEquals(0, controller.bestAttempts)
        device.failLoop = false
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(13))
        val loop = assertNotNull(device.loop)
        assertEquals(13, loop.fd)
        assertTrue(bridge.runtimeSnapshot().tunnelStarted)
        assertTrue(bridge.runtimeSnapshot().connectIssued)
        assertEquals(1, controller.bestAttempts)
        assertEquals(UrnetworkSdkBridge.AttachResult.Failed("IoLoop already attached"), bridge.attachRelayTun(14))
        assertSame(loop, device.loop)

        loop.close()
        assertFalse(bridge.isRunning())
        assertFalse(device.tunnelStarted)
        assertEquals(listOf("io-loop-ended"), deaths)
        bridge.stop()
        assertEquals(1, device.closeCount)
        assertEquals(1, deaths.size)
    }

    @Test
    fun `relay shutdown closes the loop without consumer connection or crash notification`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachRelayTun(0))
        assertTrue(device.tunnelStarted)
        assertFalse(bridge.runtimeSnapshot().connectIssued)
        assertEquals(0, controller.bestAttempts)

        bridge.stop()
        assertTrue(assertNotNull(device.loop).closed)
        assertEquals(1, device.closeCount)
        assertFalse(device.tunnelStarted)
        assertTrue(deaths.isEmpty())
    }

    @Test
    fun `invalid preference is ignored and unavailable controller falls back on consumer attach`() = session {
        var attempts = 0
        space.deviceFactory = {
            DeviceLocal(networkSpace = space, openLocations = {
                attempts++
                error("locations unavailable")
            })
        }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        bridge.setPreferredLocation(UrnetworkLocationSelection("invalid", null, " "))
        bridge.connectPreferredLocation()
        assertFalse(bridge.runtimeSnapshot().connectIssued)
        assertEquals(0, attempts)
        assertNull(bridge.openLocationsViewController())
        bridge.setPreferredLocation(UrnetworkLocationSelection(" fr ", null, "Paris"))
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(21))
        assertEquals(2, attempts)
        assertEquals(1, controller.bestAttempts)
        assertTrue(bridge.runtimeSnapshot().connectIssued)
    }

    @Test
    fun `missing state failed construction and absent routing controller allow a clean restart`() = session {
        space.asyncLocalState.localState = null
        assertFalse(bridge.initDeviceForLocations("session", ""))
        assertEquals(UrnetworkSdkBridge.StartResult.Failed("URnetwork localState not ready"), start())
        space.asyncLocalState.localState = LocalState()
        space.deviceFactory = { error("device rejected") }
        assertFalse(bridge.initDeviceForLocations("session", ""))
        assertEquals(UrnetworkSdkBridge.StartResult.Failed("DeviceLocal init failed: device rejected"), start())
        space.deviceFactory = { DeviceLocal(networkSpace = space).apply { controller = null } }
        assertEquals(UrnetworkSdkBridge.StartResult.Failed("ConnectViewController unavailable"), start())
        val failed = device
        assertEquals(1, failed.closeCount)
        assertNull(failed.refreshListener)
        assertFalse(bridge.isDeviceAvailable())
        assertFalse(bridge.isRunning())

        space.deviceFactory = { DeviceLocal(networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertSame(local.provideSecretKeys, device.provideSecretKeys)
        assertTrue(bridge.isRunning())
    }

    @Test
    fun `balance keeps the first result and uses it after errors timeout or shutdown`() = session {
        val api = Api()
        space.deviceFactory = { DeviceLocal(readApi = { api }, networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        api.balance = { it.result(null, Exception("unavailable")) }
        assertNull(bridge.fetchSubscriptionBalance())

        val expected = UrnetworkSdkBridge.SubscriptionBalanceSnapshot(80, 5, 100, 15, "basic", "store")
        api.balance = {
            it.result(SubscriptionBalanceResult(80, 5, 100, Subscription("basic", "store")), null)
            it.result(null, null)
            error("after callback")
        }
        assertEquals(expected, bridge.fetchSubscriptionBalance())
        api.balance = { error("before callback") }
        assertEquals(expected, bridge.fetchSubscriptionBalance())
        api.balance = { it.result(null, null) }
        assertEquals(expected, bridge.fetchSubscriptionBalance())
        api.balance = {}
        assertEquals(expected, bridge.fetchSubscriptionBalance())

        api.balance = { it.result(SubscriptionBalanceResult(25, 1, 60_000_000_000L, null), null) }
        val updated = UrnetworkSdkBridge.SubscriptionBalanceSnapshot(25, 1, 60_000_000_000L, 59_999_999_974L, null, null)
        assertEquals(updated, bridge.fetchSubscriptionBalance())
        bridge.stop()
        assertEquals(updated, bridge.fetchSubscriptionBalance())
    }

    @Test
    fun `account callbacks count unknown events only in the total and ignore duplicate results`() = session {
        val api = Api()
        space.deviceFactory = { DeviceLocal(readApi = { api }, networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val entries = AccountPointsList(
            AccountPoint("payout", 1_000_000),
            null,
            AccountPoint("PAYOUT_LINKED_ACCOUNT", 2_000_000),
            AccountPoint("PAYOUT_RELIABILITY", 3_000_000),
            AccountPoint("PAYOUT_MULTIPLIER", 4_000_000),
            AccountPoint("other", 5_000_000),
            AccountPoint(null, 6_000_000),
        )
        api.points = {
            it.result(AccountPointsResult(entries), null)
            it.result(null, null)
            error("after callback")
        }
        api.reliability = {
            it.result(GetNetworkReliabilityResult(ReliabilityWindow(0.75)), null)
            it.result(null, null)
            error("after callback")
        }
        api.referrals = {
            it.result(GetNetworkReferralCodeResult(4), null)
            it.result(null, null)
            error("after callback")
        }

        assertEquals(UrnetworkSdkBridge.AccountPointsSnapshot(21.0, 1.0, 2.0, 3.0, 4.0), bridge.fetchAccountPoints())
        assertEquals(0.75, bridge.fetchNetworkReliability())
        assertEquals(4L, bridge.fetchReferralCount())
        api.points = { it.result(AccountPointsResult(null), null) }
        api.reliability = { it.result(GetNetworkReliabilityResult(null), null) }
        assertEquals(UrnetworkSdkBridge.AccountPointsSnapshot(0.0, 0.0, 0.0, 0.0, 0.0), bridge.fetchAccountPoints())
        assertNull(bridge.fetchNetworkReliability())
    }

    @Test
    fun `account operations tolerate unavailable API missing results failures and timeouts`() = session {
        val api = Api()
        var unavailable = true
        space.deviceFactory = {
            DeviceLocal(readApi = { check(!unavailable); api }, networkSpace = space)
        }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        suspend fun assertNoMetrics() {
            assertNull(bridge.fetchAccountPoints())
            assertNull(bridge.fetchNetworkReliability())
            assertNull(bridge.fetchReferralCount())
        }

        assertNoMetrics()
        assertNull(bridge.fetchSubscriptionBalance())
        unavailable = false
        assertNoMetrics()
        api.points = { error("unavailable") }
        api.reliability = { error("unavailable") }
        api.referrals = { error("unavailable") }
        assertNoMetrics()
        for (error in listOf(null, Exception("unavailable"))) {
            api.points = { it.result(null, error) }
            api.reliability = { it.result(null, error) }
            api.referrals = { it.result(null, error) }
            assertNoMetrics()
        }
    }

    @Test
    fun `failed consumer request keeps loop available and shutdown releases the failed session`() = session {
        assertTrue(bridge.initDeviceForLocations("session", ""))
        val original = device
        space.asyncLocalState.localState = null
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertSame(original, device)
        controller.failConnect = true
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(42))
        assertTrue(bridge.runtimeSnapshot().tunnelStarted)
        assertFalse(bridge.runtimeSnapshot().connectIssued)
        assertEquals(1, controller.bestAttempts)
        controller.failConnect = false
        bridge.connectBestAvailable()
        assertTrue(bridge.runtimeSnapshot().connectIssued)
        assertEquals(2, controller.bestAttempts)

        val manager = assertNotNull(UrnetworkRuntime.manager())
        val stale = assertNotNull(original.refreshListener)
        bridge.stop()
        assertNull(manager.activeNetworkSpace)
        assertTrue(assertNotNull(original.loop).closed)
        assertEquals(1, original.closeCount)
        assertTrue(deaths.isEmpty())
        space = UrnetworkRuntime.ensure(app)
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        stale.jwtRefreshed("stale")
        assertNull(config.snapshot.byClientJwt)
        assertFalse(bridge.runtimeSnapshot().tunnelStarted)
        assertFalse(bridge.runtimeSnapshot().connectIssued)
        assertEquals(0, device.closeCount)
        assertEquals(0, controller.bestAttempts)
    }
}
