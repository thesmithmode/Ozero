package ru.ozero.commonvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertNull
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
class PhysicalNetworkSelectionTest {
    @Test
    fun `only one validated internet network can identify an automatic retry history`() {
        val service = spyk(Robolectric.buildService(OzeroVpnService::class.java).get())
        val connectivity = mockk<ConnectivityManager>()
        val wifi = mockk<Network>()
        val mobile = mockk<Network>()
        val vpn = mockk<Network>()
        val offline = mockk<Network>()
        val unvalidated = mockk<Network>()
        val unknown = mockk<Network>()
        every { service.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivity
        every { connectivity.getNetworkCapabilities(wifi) } returns caps(vpn = false, internet = true, validated = true)
        every { connectivity.getNetworkCapabilities(mobile) } returns
            caps(vpn = false, internet = true, validated = true)
        every { connectivity.getNetworkCapabilities(vpn) } returns caps(vpn = true, internet = true, validated = true)
        every { connectivity.getNetworkCapabilities(offline) } returns
            caps(vpn = false, internet = false, validated = true)
        every { connectivity.getNetworkCapabilities(unvalidated) } returns
            caps(vpn = false, internet = true, validated = false)
        every { connectivity.getNetworkCapabilities(unknown) } returns null
        every { connectivity.allNetworks } returns arrayOf(vpn, offline, unvalidated, unknown)

        assertNull(service.physicalNetwork())
        every { connectivity.allNetworks } returns arrayOf(vpn, offline, unvalidated, unknown, wifi)
        assertSame(wifi, service.physicalNetwork())
        every { connectivity.allNetworks } returns arrayOf(wifi, mobile)
        assertNull(service.physicalNetwork())
    }

    @Test
    fun `unavailable connectivity information disables network scoped retry history`() {
        val service = spyk(Robolectric.buildService(OzeroVpnService::class.java).get())
        every { service.getSystemService(Context.CONNECTIVITY_SERVICE) } returns null
        assertNull(service.physicalNetwork())
        every { service.getSystemService(Context.CONNECTIVITY_SERVICE) } throws SecurityException("unavailable")
        assertNull(service.physicalNetwork())
    }

    private fun caps(vpn: Boolean, internet: Boolean, validated: Boolean): NetworkCapabilities = mockk {
        every { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns vpn
        every { hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns internet
        every { hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns validated
    }

    private fun OzeroVpnService.physicalNetwork(): Any? =
        OzeroVpnService::class.java.getDeclaredMethod("physicalNetwork").let {
            it.isAccessible = true
            it.invoke(this)
        }
}
