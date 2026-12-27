package ru.ozero.singboxprocess

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.InetAddresses
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AndroidConnectionOwnerTest {
    private val context = mockk<Context>()
    private val connectivity = mockk<ConnectivityManager>()
    private val packages = mockk<PackageManager>()

    @Test
    fun `returns all packages belonging to the socket owner`() {
        val source = InetSocketAddress("192.0.2.1", 1234)
        val destination = InetSocketAddress("198.51.100.2", 443)
        every { connectivity.getConnectionOwnerUid(6, source, destination) } returns 10042
        every { context.packageManager } returns packages
        every { packages.getPackagesForUid(10042) } returns arrayOf("org.example.one", "org.example.two")

        assertEquals(
            listOf("org.example.one", "org.example.two"),
            connectionOwnerPackages(context, connectivity, 6, "192.0.2.1", 1234, "198.51.100.2", 443),
        )
    }

    @Test
    fun `unknown uid and package lookup failure remain unidentified`() {
        val source = InetSocketAddress("192.0.2.1", 1234)
        val destination = InetSocketAddress("198.51.100.2", 443)
        every { connectivity.getConnectionOwnerUid(17, source, destination) } returnsMany listOf(-1, 10042)
        every { context.packageManager } returns packages
        every { packages.getPackagesForUid(10042) } throws SecurityException()
        repeat(2) {
            val result = connectionOwnerPackages(context, connectivity, 17, "192.0.2.1", 1234, "198.51.100.2", 443)
            assertTrue(result.isEmpty())
        }
        verify(exactly = 1) { context.packageManager }
    }

    @Test
    fun `ipv6 owner without packages remains unidentified`() {
        val source = InetSocketAddress("2001:db8::1", 1234)
        val destination = InetSocketAddress("2001:db8::2", 443)
        every { connectivity.getConnectionOwnerUid(17, source, destination) } returns 10042
        every { context.packageManager } returns packages
        every { packages.getPackagesForUid(10042) } returns null

        assertTrue(
            connectionOwnerPackages(context, connectivity, 17, "2001:db8::1", 1234, "2001:db8::2", 443).isEmpty(),
        )
    }

    @Test
    fun `invalid addresses ports and protocols never query ownership`() {
        assertTrue(connectionOwnerPackages(context, connectivity, 1, "192.0.2.1", 1, "198.51.100.2", 2).isEmpty())
        val badPort = connectionOwnerPackages(context, connectivity, 6, "192.0.2.1", -1, "198.51.100.2", 2)
        val badAddress = connectionOwnerPackages(context, connectivity, 6, "example.org", 1, "198.51.100.2", 2)
        assertTrue(badPort.isEmpty())
        assertTrue(badAddress.isEmpty())
        verify { connectivity wasNot Called }
    }

    @Test
    fun `non numeric and malformed endpoints never query ownership`() {
        val addresses = listOf(
            "", "localhost", "127.1", "1..0.1", "256.0.0.1", "1234.0.0.1",
            "1a.0.0.1", "::gg", "::1%", "::1%bad%scope", "::1%bad!",
        )
        for (address in addresses) {
            assertTrue(connectionOwnerPackages(context, connectivity, 6, address, 1, "192.0.2.1", 2).isEmpty())
            assertTrue(connectionOwnerPackages(context, connectivity, 6, "192.0.2.1", 1, address, 2).isEmpty())
        }
        assertTrue(connectionOwnerPackages(context, connectivity, 6, "192.0.2.1", 1, "192.0.2.2", 65536).isEmpty())
        verify { connectivity wasNot Called }
    }

    @Test
    fun `ipv6 socket owner is resolved using numeric endpoints`() {
        val source = InetSocketAddress("2001:db8::1", 1234)
        val destination = InetSocketAddress("2001:db8::2", 443)
        every { connectivity.getConnectionOwnerUid(17, source, destination) } returns 10042
        every { context.packageManager } returns packages
        every { packages.getPackagesForUid(10042) } returns arrayOf("org.example.ipv6")
        assertEquals(
            listOf("org.example.ipv6"),
            connectionOwnerPackages(context, connectivity, 17, "2001:db8::1", 1234, "2001:db8::2", 443),
        )
    }

    @Test
    fun `vpn ownership denial remains unidentified`() {
        val source = InetSocketAddress("192.0.2.1", 1234)
        val destination = InetSocketAddress("198.51.100.2", 443)
        every { connectivity.getConnectionOwnerUid(6, source, destination) } throws SecurityException()
        assertTrue(connectionOwnerPackages(context, connectivity, 6, "192.0.2.1", 1234, "198.51.100.2", 443).isEmpty())
        verify { context wasNot Called }
    }

    @Test
    @Config(sdk = [28])
    fun `older Android never queries ownership`() {
        assertTrue(connectionOwnerPackages(context, connectivity, 6, "192.0.2.1", 1234, "198.51.100.2", 443).isEmpty())
        verify { connectivity wasNot Called }
    }

    @Test
    fun `scoped numeric IPv6 endpoints are passed to Android parser without name resolution`() {
        val sourceAddress = "fe80::1%net_1-2.3"
        val destinationAddress = "2001:db8::2"
        val sourceIp = java.net.InetAddress.getByName("fe80::1")
        val destinationIp = java.net.InetAddress.getByName(destinationAddress)
        val source = InetSocketAddress(sourceIp, 1234)
        val destination = InetSocketAddress(destinationIp, 443)
        every { connectivity.getConnectionOwnerUid(17, source, destination) } returns 10042
        every { context.packageManager } returns packages
        every { packages.getPackagesForUid(10042) } returns arrayOf("org.example.scoped")

        mockkStatic(InetAddresses::class) {
            every { InetAddresses.parseNumericAddress(sourceAddress) } returns sourceIp
            every { InetAddresses.parseNumericAddress(destinationAddress) } returns destinationIp
            assertEquals(
                listOf("org.example.scoped"),
                connectionOwnerPackages(context, connectivity, 17, sourceAddress, 1234, destinationAddress, 443),
            )
            verify(exactly = 1) { InetAddresses.parseNumericAddress(sourceAddress) }
        }
    }
}
