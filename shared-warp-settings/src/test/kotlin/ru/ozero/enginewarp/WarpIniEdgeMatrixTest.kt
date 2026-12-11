package ru.ozero.enginewarp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpIniEdgeMatrixTest {

    @Test
    fun `parser selects first address of each family and retains explicit cidrs`() {
        val parsed = WarpConfParser.parse(
            """
            key = outside-interface
            [Interface]
            PrivateKey = private
            Address = , 10.0.0.2/24, 10.0.0.3/32, 2001:db8::2/64, 2001:db8::3
            [Peer]
            PublicKey = peer
            Endpoint = host:2408
            """.trimIndent(),
        ).getOrThrow()

        assertEquals("10.0.0.2/24", parsed.interfaceAddressV4)
        assertEquals("2001:db8::2/64", parsed.interfaceAddressV6)
    }

    @Test
    fun `parser handles hex payload validation for every input shape`() {
        val parsed = WarpConfParser.parse(
            """
            [Interface]
            PrivateKey = private
            Address = 10.0.0.2
            I1 = 0xA0B1
            I2 = <b 0Xa0b1>
            I3 = 0x1
            I4 = <b 0x010>
            I5 = <b 0x0g>
            [Peer]
            PublicKey = peer
            Endpoint = host:2408
            """.trimIndent(),
        ).getOrThrow()

        assertEquals("a0b1", parsed.awgParams.payloadHexI1)
        assertEquals("a0b1", parsed.awgParams.payloadHexI2)
        assertEquals(AwgParams.DEFAULT_I3, parsed.awgParams.specialJunk3)
        assertEquals(AwgParams.DEFAULT_I4, parsed.awgParams.specialJunk4)
        assertEquals(AwgParams.DEFAULT_I5, parsed.awgParams.payloadPacketSizeCount3)
    }

    @Test
    fun `parser rejects a non hex character after a valid payload prefix`() {
        val parsed = WarpConfParser.parse(
            """
            [Interface]
            PrivateKey = private
            Address = 10.0.0.2
            I1 = 0x01g2
            [Peer]
            PublicKey = peer
            Endpoint = host:2408
            """.trimIndent(),
        ).getOrThrow()

        assertEquals(null, parsed.awgParams.payloadHexI1)
        assertEquals(AwgParams.DEFAULT_I1, parsed.awgParams.payloadPacketSizeCount1)
    }

    @Test
    fun `builder omits zero optional fields and invalidates stale known preserved keys`() {
        val generated = WarpIniBuilder.build(sampleWarpConfig().copy(awgParams = AwgParams.VANILLA))
        val merged = WarpIniBuilder.build(
            sampleWarpConfig().copy(awgParams = AwgParams.VANILLA),
            """
            text before any section is ignored
            [Interface]
            Jc = 10
            S3 = 20
            I1 = 30
            VendorExtension = keep
            [Custom]
            Opaque = preserved
            """.trimIndent(),
        )

        assertFalse(generated.contains("S3 ="))
        assertFalse(generated.contains("S4 ="))
        assertFalse(generated.contains("I1 ="))
        assertFalse(merged.contains("Jc = 10"))
        assertFalse(merged.contains("S3 = 20"))
        assertFalse(merged.contains("I1 = 30"))
        assertTrue(merged.contains("VendorExtension = keep"))
        assertTrue(merged.contains("Opaque = preserved"))
    }

    @Test
    fun `builder keeps malformed section text in the active section and adds a missing peer`() {
        val merged = WarpIniBuilder.build(
            sampleWarpConfig(),
            """
            [interface]
            VendorExtension = keep
            [Peer
            Opaque = still interface data
            """.trimIndent(),
        )

        assertTrue(merged.startsWith("[interface]"))
        assertTrue(merged.contains("[Peer\nOpaque = still interface data"))
        assertTrue(merged.contains("[Peer]\nPublicKey = peer"))
        assertTrue(merged.contains("VendorExtension = keep"))
    }

    @Test
    fun `dns provider catalog distinguishes only system resolver`() {
        assertTrue(DoHProvider.SYSTEM.isSystem)
        DoHProvider.entries.filterNot { it == DoHProvider.SYSTEM }.forEach { provider ->
            assertFalse(provider.isSystem, provider.name)
            assertTrue(provider.displayName.isNotBlank(), provider.name)
            assertTrue(provider.url.startsWith("https://"), provider.name)
        }
    }
}

private fun sampleWarpConfig() = WarpConfig(
    privateKey = "private",
    peerPublicKey = "peer",
    peerEndpoint = "host:2408",
    interfaceAddressV4 = "10.0.0.2/32",
    interfaceAddressV6 = "",
)
