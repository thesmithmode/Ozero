package ru.ozero.enginewarp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpConfParserBranchMatrixTest {

    @Test
    fun `missing optional peer and interface values use defaults`() {
        val parsed = WarpConfParser.parse(
            """
            [Interface]
            PrivateKey = private
            Address =  
            [Peer]
            PublicKey = peer
            Endpoint = host:2408
            """.trimIndent(),
        ).getOrThrow()

        assertEquals("", parsed.interfaceAddressV4)
        assertEquals("", parsed.interfaceAddressV6)
        assertEquals(WarpConfig.DEFAULT_DNS, parsed.dnsServers)
        assertEquals(WarpConfig.DEFAULT_ALLOWED_IPS, parsed.allowedIps)
        assertEquals(WarpConfig.DEFAULT_MTU, parsed.mtu)
        assertEquals(WarpConfig.DEFAULT_KEEPALIVE, parsed.keepaliveSeconds)
    }

    @Test
    fun `numeric overflow falls back independently for wireguard and awg options`() {
        val parsed = WarpConfParser.parse(
            """
            [Interface]
            PrivateKey = private
            Address = 10.0.0.2/32
            MTU = 999999999999999999999999999999
            Jc = 999999999999999999999999999999
            Jmin = 999999999999999999999999999999
            Jmax = 999999999999999999999999999999
            S1 = 999999999999999999999999999999
            S2 = 999999999999999999999999999999
            H1 = 999999999999999999999999999999
            H2 = 999999999999999999999999999999
            H3 = 999999999999999999999999999999
            H4 = 999999999999999999999999999999
            I1 = 999999999999999999999999999999
            I2 = 999999999999999999999999999999
            I3 = 999999999999999999999999999999
            I4 = 999999999999999999999999999999
            I5 = 999999999999999999999999999999
            [Peer]
            PublicKey = peer
            Endpoint = host:2408
            PersistentKeepalive = 999999999999999999999999999999
            """.trimIndent(),
        ).getOrThrow()

        assertEquals(WarpConfig.DEFAULT_MTU, parsed.mtu)
        assertEquals(WarpConfig.DEFAULT_KEEPALIVE, parsed.keepaliveSeconds)
        assertEquals(AwgParams.DEFAULT_JC, parsed.awgParams.junkPacketCount)
        assertEquals(AwgParams.DEFAULT_JMIN, parsed.awgParams.junkPacketMinSize)
        assertEquals(AwgParams.DEFAULT_JMAX, parsed.awgParams.junkPacketMaxSize)
        assertEquals(AwgParams.DEFAULT_S1, parsed.awgParams.initPacketJunkSize)
        assertEquals(AwgParams.DEFAULT_S2, parsed.awgParams.responsePacketJunkSize)
        assertEquals(AwgParams.DEFAULT_H1, parsed.awgParams.initPacketMagicHeader)
        assertEquals(AwgParams.DEFAULT_H2, parsed.awgParams.responsePacketMagicHeader)
        assertEquals(AwgParams.DEFAULT_H3, parsed.awgParams.cookieReplyMagicHeader)
        assertEquals(AwgParams.DEFAULT_H4, parsed.awgParams.transportMagicHeader)
        assertEquals(AwgParams.DEFAULT_I1, parsed.awgParams.payloadPacketSizeCount1)
        assertEquals(AwgParams.DEFAULT_I2, parsed.awgParams.payloadPacketSizeCount2)
        assertEquals(AwgParams.DEFAULT_I3, parsed.awgParams.specialJunk3)
        assertEquals(AwgParams.DEFAULT_I4, parsed.awgParams.specialJunk4)
        assertEquals(AwgParams.DEFAULT_I5, parsed.awgParams.payloadPacketSizeCount3)
    }

    @Test
    fun `address family selection handles ipv4 only ipv6 only and no matching values`() {
        val ipv4Only = parseConfig(address = "10.1.0.2")
        val ipv6Only = parseConfig(address = "2001:db8::2")
        val neither = parseConfig(address = " , ")

        assertEquals("10.1.0.2/32", ipv4Only.interfaceAddressV4)
        assertEquals("", ipv4Only.interfaceAddressV6)
        assertEquals("", ipv6Only.interfaceAddressV4)
        assertEquals("2001:db8::2/128", ipv6Only.interfaceAddressV6)
        assertEquals("", neither.interfaceAddressV4)
        assertEquals("", neither.interfaceAddressV6)
    }

    @Test
    fun `slot data equality copy and destructuring cover all stored fields`() {
        val config = WarpConfig(
            privateKey = "private",
            peerPublicKey = "peer",
            peerEndpoint = "host:2408",
            interfaceAddressV4 = "10.0.0.2/32",
            interfaceAddressV6 = "",
        )
        val original = WarpConfigSlot(
            id = "id",
            name = "Primary",
            config = config,
            rawIniOverride = "[Peer]",
            endpointList = listOf("host:2408"),
        )
        val equalCopy = original.copy()
        val id = original.component1()
        val name = original.component2()
        val copiedConfig = original.component3()
        val active = original.component4()
        val rawIni = original.component5()
        val endpoints = original.component6()
        val nullArgument: Any? = null

        assertEquals(original, equalCopy)
        assertEquals(original.hashCode(), equalCopy.hashCode())
        assertTrue(original == original)
        assertFalse(original.equals(nullArgument))
        assertFalse(original.equals("id"))
        assertEquals("id", id)
        assertEquals("Primary", name)
        assertEquals(config, copiedConfig)
        assertFalse(active)
        assertEquals("[Peer]", rawIni)
        assertEquals(listOf("host:2408"), endpoints)
        assertNotEquals(original, original.copy(id = "other"))
        assertNotEquals(original, original.copy(name = "Other"))
        assertNotEquals(original, original.copy(config = config.copy(peerEndpoint = "other:2408")))
        assertNotEquals(original, original.copy(isActive = true))
        assertNotEquals(original, original.copy(rawIniOverride = null))
        assertNotEquals(original, original.copy(endpointList = emptyList()))
    }
}

private fun parseConfig(address: String) = WarpConfParser.parse(
    """
    [Interface]
    PrivateKey = private
    Address = $address
    [Peer]
    PublicKey = peer
    Endpoint = host:2408
    """.trimIndent(),
).getOrThrow()
