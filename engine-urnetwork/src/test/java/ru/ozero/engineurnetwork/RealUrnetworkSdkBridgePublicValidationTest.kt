package ru.ozero.engineurnetwork

import android.app.Application
import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationId
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class RealUrnetworkSdkBridgePublicValidationTest {

    @Test
    fun `blank JWT is rejected before the SDK startup path`() = runTest {
        val bridge = bridge()

        val result = bridge.start(
            walletAddress = "wallet",
            apiUrl = "https://api.example.test",
            connectUrl = "https://connect.example.test",
            byClientJwt = "  \t",
        )

        val failed = assertIs<UrnetworkSdkBridge.StartResult.Failed>(result)
        assertEquals("byClientJwt is blank", failed.reason)
        assertFalse(bridge.isRunning())
        assertFalse(bridge.isDeviceAvailable())
    }

    @Test
    fun `location initialization refuses a blank JWT without creating a device`() = runTest {
        val bridge = bridge()

        assertFalse(bridge.initDeviceForLocations("\n ", walletAddress = "wallet"))
        assertFalse(bridge.isDeviceAvailable())
    }

    @Test
    fun `attach operations translate invalid and stopped states to failures`() = runTest {
        val bridge = bridge()

        val invalidFd = assertIs<UrnetworkSdkBridge.AttachResult.Failed>(bridge.attachTun(-1))
        val stoppedConsumer = assertIs<UrnetworkSdkBridge.AttachResult.Failed>(bridge.attachTun(41))
        val stoppedRelay = assertIs<UrnetworkSdkBridge.AttachResult.Failed>(bridge.attachRelayTun(42))

        assertEquals("invalid fd=-1", invalidFd.reason)
        assertEquals("bridge stopped - attachTun aborted", stoppedConsumer.reason)
        assertEquals("bridge stopped - attachTun aborted", stoppedRelay.reason)
    }

    @Test
    fun `uninitialized bridge exposes empty status and subscription state`() = runTest {
        val bridge = bridge()

        assertNull(bridge.selectedLocation())
        assertNull(bridge.selectedLocationInfo())
        assertNull(bridge.connectionStatus())
        assertNull(bridge.fetchSubscriptionBalance())
        assertEquals(UrnetworkSdkBridge.RuntimeSnapshot(), bridge.runtimeSnapshot())
        assertEquals("device=null", bridge.relayDiagnostics())
    }

    @Test
    fun `SDK location token maps fields and safely defaults when getters throw`() {
        val location = mockk<ConnectLocation>()
        val locationId = mockk<ConnectLocationId>()
        every { location.countryCode } returns "us"
        every { location.region } returns "California"
        every { location.city } returns "San Francisco"
        every { location.connectLocationId } returns locationId
        every { locationId.bestAvailable } returns true

        val token = SdkLocationToken(location)
        assertEquals("us", token.countryCode)
        assertEquals("California", token.region)
        assertEquals("San Francisco", token.city)
        assertEquals(true, token.bestAvailable)

        every { location.region } returns ""
        every { location.city } returns ""
        every { location.connectLocationId } returns null
        val countryOnly = SdkLocationToken(location)
        assertEquals("us", countryOnly.countryCode)
        assertNull(countryOnly.region)
        assertNull(countryOnly.city)
        assertFalse(countryOnly.bestAvailable)

        val brokenLocation = mockk<ConnectLocation>()
        every { brokenLocation.countryCode } throws IllegalStateException("country unavailable")
        every { brokenLocation.region } throws IllegalStateException("region unavailable")
        every { brokenLocation.city } throws IllegalStateException("city unavailable")
        every { brokenLocation.connectLocationId } throws IllegalStateException("id unavailable")

        val safeToken = SdkLocationToken(brokenLocation)
        assertNull(safeToken.countryCode)
        assertNull(safeToken.region)
        assertNull(safeToken.city)
        assertEquals(false, safeToken.bestAvailable)
    }

    private fun bridge(): RealUrnetworkSdkBridge =
        RealUrnetworkSdkBridge(app = mockk<Application>(relaxed = true))
}
