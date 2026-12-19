package ru.ozero.desktop.engines.gfvpn

import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class GfVpnWireGuardImportTest {
    private val secret = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val peer = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val defaults = mapOf("privatekey" to secret, "publickey" to peer, "address" to "192.0.2.3")

    private fun parse(query: Map<String, String>) =
        GfVpnWireGuardLinks.fromLink("", "peer.example", 51820, query, "")

    @Test
    fun `all supported key and address spellings import the same profile`() {
        val expected = parse(defaults)
        assertEquals("WARP", expected.name)
        assertEquals(listOf("192.0.2.3/32"), expected.localAddresses)
        val variants = listOf(
            mapOf("pk" to secret, "peer_pk" to peer, "local_address" to "192.0.2.3"),
            mapOf("private_key" to secret, "publicKey" to peer, "ip" to "192.0.2.3"),
            mapOf("private_key" to secret, "peer_public_key" to peer, "address" to "192.0.2.3"),
        )
        for (variant in variants) assertEquals(expected, parse(variant))
        for (field in defaults.keys) {
            assertThrows(IllegalArgumentException::class.java) { parse(defaults - field) }
        }
    }

    @Test
    fun `invalid IPv6 literals and invalid prefix lengths are refused before startup`() {
        for (bad in listOf("::::/64", "ab:xyz/128", "2001:db8::1/129", "192.0.2.3/-1", "192.0.2.1/32/4")) {
            assertThrows(IllegalArgumentException::class.java) { parse(defaults + ("address" to bad)) }
        }
        val addresses = "2001:db8::1/64,192.0.2.3/24"
        assertEquals(addresses.split(','), parse(defaults + ("address" to addresses)).localAddresses)
    }

    @Test
    fun `malformed and overflowing MTU values are distinct from an omitted MTU`() {
        for (invalid in listOf("oops", "2147483648", "-1", "575", "9001")) {
            assertThrows(IllegalArgumentException::class.java) { parse(defaults + ("mtu" to invalid)) }
        }
        for (valid in listOf(0, 576, 9000)) {
            assertEquals(valid, parse(defaults + ("mtu" to " $valid ")).mtu)
        }
        assertEquals(0, parse(defaults + ("mtu" to " ")).mtu)
    }

    @Test
    fun `INI ignores comments and unknown lines and prefers peer reserved bytes`() {
        val config = """
            [Interface]
            # comment
            unknown
            [unfinished
            PrivateKey = $secret
            Address = 192.0.2.3
            Reserved = 1,2,3
            [Peer]
            PublicKey = $peer
            Endpoint = peer.example:1
            Reserved = 0,128,255
        """.trimIndent()
        val node = GfVpnWireGuardLinks.parseConf(config)
        assertEquals(listOf(0, 128, 255), node.reserved)
        val fallback = config.substringBeforeLast("Reserved")
        assertEquals(listOf(1, 2, 3), GfVpnWireGuardLinks.parseConf(fallback).reserved)
        for (invalid in listOf(0, 65536)) {
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnWireGuardLinks.parseConf(config.replace("example:1", "example:$invalid"))
            }
        }
        assertEquals(1, node.port)
        assertFalse(node.link.contains("mtu="))
        for (field in listOf("PrivateKey", "PublicKey", "Address")) {
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnWireGuardLinks.parseConf(config.replace(field, "unknown"))
            }
        }
    }

    @Test
    fun `reserved requires exactly three unsigned bytes in either format`() {
        for (bad in listOf("-1,2,3", "1,x,3", "AQI=", "AQIDBA==")) {
            assertThrows(IllegalArgumentException::class.java) { GfVpnWireGuardLinks.parseReserved(bad) }
        }
        assertEquals(listOf(0, 128, 255), GfVpnWireGuardLinks.parseReserved("AID/"))
        assertFalse(GfVpnWireGuardLinks.toLink(parse(defaults)).contains("reserved="))
    }
}
