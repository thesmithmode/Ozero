package ru.ozero.enginewarp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpIniMergeBranchTest {

    @Test
    fun `repeated merges preserve section spacing and opaque lines`() {
        val config = WarpConfig(
            privateKey = "private", peerPublicKey = "peer", peerEndpoint = "host:2408",
            interfaceAddressV4 = "10.0.0.2/32", interfaceAddressV6 = "",
        )
        val raw = "[Interface]\nVendor = keep\n\n[Peer]\nEndpoint = host:2408\n\n[Extra]\nValue = keep"
        val first = WarpIniBuilder.build(config, raw)
        val second = WarpIniBuilder.build(config, first)
        assertEquals(first, second)
        assertEquals(second, WarpIniBuilder.build(config, second))
        assertTrue(second.contains("Vendor = keep"))
        assertTrue(second.contains("[Extra]\nValue = keep"))
    }

    @Test
    fun `merge keeps one current value for duplicate known keys and preserves opaque settings`() {
        val generated = WarpConfig(
            privateKey = "current-private",
            peerPublicKey = "current-peer",
            peerEndpoint = "new.example:2408",
            interfaceAddressV4 = "10.0.0.2/32",
            interfaceAddressV6 = "",
        )
        val merged = WarpIniBuilder.build(
            generated,
            """
                |[Interface]
                |PrivateKey = stale-one
                |PrivateKey = stale-two
                |VendorOption = keep-me
                |
                |[Peer]
                |PresharedKey = keep-this-too
                |Endpoint = stale.example:2408
                |
            """.trimMargin(),
        )

        assertEquals(1, Regex("(?m)^PrivateKey = current-private$").findAll(merged).count())
        assertEquals(1, Regex("(?m)^Endpoint = new.example:2408$").findAll(merged).count())
        assertTrue(merged.contains("VendorOption = keep-me"))
        assertTrue(merged.contains("PresharedKey = keep-this-too"))
        assertTrue(!merged.contains("stale-one"))
        assertTrue(!merged.contains("stale-two"))
        assertTrue(!merged.contains("stale.example"))
    }

    @Test
    fun `merge retains opaque values from repeated case insensitive sections`() {
        val generated = WarpConfig(
            privateKey = "private",
            peerPublicKey = "peer",
            peerEndpoint = "host:2408",
            interfaceAddressV4 = "10.0.0.2/32",
            interfaceAddressV6 = "",
        )
        val merged = WarpIniBuilder.build(
            generated,
            """
                |[Interface]
                |VendorOne = first
                |[interface]
                |VendorTwo = second
                |[Peer]
                |Endpoint = host:2408
                |
            """.trimMargin(),
        )

        assertTrue(merged.contains("[Interface]"))
        assertTrue(merged.contains("VendorOne = first"))
        assertTrue(merged.contains("VendorTwo = second"))
    }
}
