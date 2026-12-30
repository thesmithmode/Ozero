package ru.ozero.commonvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import io.mockk.every
import io.mockk.spyk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
class OzeroVpnServiceNetworkRuntimeTest : OzeroVpnServiceRuntimeFixture() {

    @Test
    fun `logActiveExternalVpn returns false when connectivity service is absent`() {
        val service = Robolectric.buildService(OzeroVpnService::class.java).get()

        assertFalse(service.callLogActiveExternalVpn())
    }

    @Test
    fun `logActiveExternalVpn ignores networks without capabilities and non vpn networks`() {
        val service = preparedService()
        val connectivityManager = RuntimeEnvironment.getApplication()
            .getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivityManager) as ShadowConnectivityManager
        val noCapsNetwork = ShadowNetwork.newInstance(101)
        val wifiNetwork = ShadowNetwork.newInstance(102)
        val wifiCaps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(wifiCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowConnectivity.addNetwork(noCapsNetwork, null)
        shadowConnectivity.addNetwork(wifiNetwork, null)
        shadowConnectivity.setNetworkCapabilities(wifiNetwork, wifiCaps)

        assertFalse(service.callLogActiveExternalVpn())
    }

    @Test
    fun `logActiveExternalVpn detects external vpn network`() {
        val service = preparedService()
        val connectivityManager = RuntimeEnvironment.getApplication()
            .getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivityManager) as ShadowConnectivityManager
        val vpnNetwork = ShadowNetwork.newInstance(103)
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowConnectivity.addNetwork(vpnNetwork, null)
        shadowConnectivity.setNetworkCapabilities(vpnNetwork, vpnCaps)

        assertTrue(service.callLogActiveExternalVpn())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun `logActiveExternalVpn treats own vpn as external before owner uid API`() {
        val service = preparedService()
        val connectivityManager = RuntimeEnvironment.getApplication()
            .getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivityManager) as ShadowConnectivityManager
        val vpnNetwork = ShadowNetwork.newInstance(105)
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        vpnCaps.trySetOwnerUid(android.os.Process.myUid())
        shadowConnectivity.addNetwork(vpnNetwork, null)
        shadowConnectivity.setNetworkCapabilities(vpnNetwork, vpnCaps)

        assertTrue(service.callLogActiveExternalVpn())
    }

    @Test
    fun `logActiveExternalVpn ignores self owned vpn network when owner uid is available`() {
        val service = preparedService()
        val connectivityManager = RuntimeEnvironment.getApplication()
            .getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivityManager) as ShadowConnectivityManager
        val vpnNetwork = ShadowNetwork.newInstance(104)
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        val ownerSet = vpnCaps.trySetOwnerUid(android.os.Process.myUid())
        shadowConnectivity.addNetwork(vpnNetwork, null)
        shadowConnectivity.setNetworkCapabilities(vpnNetwork, vpnCaps)

        if (ownerSet) {
            assertFalse(service.callLogActiveExternalVpn())
        } else {
            assertTrue(service.callLogActiveExternalVpn())
        }
    }

    @Test
    fun `logActiveExternalVpn detects vpn network owned by another uid`() {
        val service = preparedService()
        val connectivityManager = RuntimeEnvironment.getApplication()
            .getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivityManager) as ShadowConnectivityManager
        val vpnNetwork = ShadowNetwork.newInstance(106)
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        vpnCaps.trySetOwnerUid(android.os.Process.myUid() + 1)
        shadowConnectivity.addNetwork(vpnNetwork, null)
        shadowConnectivity.setNetworkCapabilities(vpnNetwork, vpnCaps)

        assertTrue(service.callLogActiveExternalVpn())
    }

    @Test
    @Config(sdk = [29])
    fun `isOwnVpnNetwork matches only current uid on owner uid capable sdk`() {
        val caps = ShadowNetworkCapabilities.newInstance()
        val ownerSet = caps.trySetOwnerUid(1234)

        assertEquals(ownerSet, isOwnVpnNetwork(caps, 1234))
        assertFalse(isOwnVpnNetwork(caps, 5678))
    }

    @Test
    @Config(sdk = [28])
    fun `isOwnVpnNetwork is disabled before owner uid api`() {
        val caps = ShadowNetworkCapabilities.newInstance()
        caps.trySetOwnerUid(1234)

        assertFalse(isOwnVpnNetwork(caps, 1234))
    }

    @Test
    fun `logActiveExternalVpn returns false for wrong connectivity service type`() {
        val service = spyk(preparedService())
        every { service.getSystemService(Context.CONNECTIVITY_SERVICE) } returns "not connectivity"

        assertFalse(service.callLogActiveExternalVpn())
    }

    @Test
    fun `logActiveExternalVpn swallows unexpected system failures`() {
        val service = spyk(preparedService())
        every { service.getSystemService(any<String>()) } throws RuntimeException("cm failed")

        assertFalse(service.callLogActiveExternalVpn())
    }
}
