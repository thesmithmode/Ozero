package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpProfileEndpointAdmissionTest {
    @Test
    fun `accepts numeric and hostname peers with valid port boundaries`() {
        val endpoints = listOf(
            "198.51.100.7:1",
            "[2001:db8::7]:65535",
            "vpn.example.org:2408",
            "vpn.example.org.:443",
        )

        for (endpoint in endpoints) {
            val result = DesktopWarpProfile.parse(profile(endpoint = endpoint))
            assertTrue(result is DesktopWarpProfileResult.Parsed, endpoint)
            assertEquals(endpoint, (result as DesktopWarpProfileResult.Parsed).profile.config.peerEndpoint)
        }
    }

    @Test
    fun `rejects malformed peer endpoints before runtime configuration is created`() {
        val endpoints = listOf(
            "198.51.100.7", "198.51.100.7:0", "198.51.100.7:65536", "198.51.100.7:abc",
            "999.51.100.7:2408", "198.051.100.7:2408", "2001:db8::7:2408",
            "[2001:db8::7]", "[2001:db8::7]:0", "[198.51.100.7]:2408",
            "[2001:db8::7%eth0]:2408", "-vpn.example:2408", "vpn..example:2408",
            "vpn example:2408", "vpn.example:2408:9",
        )

        for (endpoint in endpoints) {
            assertEquals(DesktopWarpProfileResult.InvalidProfile, DesktopWarpProfile.parse(profile(endpoint)), endpoint)
        }
    }

    @Test
    fun `rejects invalid interface prefixes in either address family`() {
        val addresses = listOf(
            "10.64.0.2/33, fd00::2/128",
            "10.64.0.2/32, fd00::2/129",
            "10.64.0.2/-1, fd00::2/128",
            "10.64.0.2/32, fd00::2/not-a-prefix",
            "10.64.0.999/32, fd00::2/128",
        )

        for (address in addresses) {
            assertEquals(
                DesktopWarpProfileResult.InvalidProfile,
                DesktopWarpProfile.parse(profile(address = address)),
                address,
            )
        }
        assertTrue(DesktopWarpProfile.parse(profile(address = "fd00::2/128")) is DesktopWarpProfileResult.Parsed)
    }

    private fun profile(
        endpoint: String = "198.51.100.7:2408",
        address: String = "10.64.0.2/32, fd00::2/128",
    ) = """
        [Interface]
        PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        Address = $address
        [Peer]
        PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        Endpoint = $endpoint
    """.trimIndent()
}
