package ru.ozero.enginewarp

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WarpModelValidationMatrixTest {

    @Test
    fun `AWG parameter bounds accept inclusive extremes`() {
        val params = AwgParams(
            junkPacketCount = AwgParams.JC_RANGE.last,
            junkPacketMinSize = AwgParams.SIZE_RANGE.first,
            junkPacketMaxSize = AwgParams.SIZE_RANGE.last,
            initPacketJunkSize = AwgParams.SIZE_RANGE.first,
            responsePacketJunkSize = AwgParams.SIZE_RANGE.last,
            initPacketMagicHeader = AwgParams.HEADER_RANGE.first,
            responsePacketMagicHeader = AwgParams.HEADER_RANGE.last,
            cookieReplyMagicHeader = 3,
            transportMagicHeader = 4,
        )

        assertEquals(AwgParams.JC_RANGE.last, params.junkPacketCount)
        assertEquals(AwgParams.SIZE_RANGE.last, params.responsePacketJunkSize)
        assertEquals(AwgParams.HEADER_RANGE.last, params.responsePacketMagicHeader)
        assertEquals(0, AwgParams.VANILLA.junkPacketCount)
    }

    @Test
    fun `AWG junk size bounds reject the opposite extremes`() {
        assertFailsWith<IllegalArgumentException> {
            AwgParams(junkPacketMinSize = AwgParams.SIZE_RANGE.last + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            AwgParams(junkPacketMaxSize = AwgParams.SIZE_RANGE.first - 1)
        }
    }

    @Test
    fun `each magic header must be distinct from every other header`() {
        val duplicatedHeaderSets = listOf(
            listOf(1L, 1L, 3L, 4L),
            listOf(1L, 2L, 1L, 4L),
            listOf(1L, 2L, 3L, 1L),
            listOf(1L, 2L, 2L, 4L),
            listOf(1L, 2L, 3L, 2L),
            listOf(1L, 2L, 3L, 3L),
        )

        duplicatedHeaderSets.forEach { values ->
            assertFailsWith<IllegalArgumentException> {
                AwgParams(
                    initPacketMagicHeader = values[0],
                    responsePacketMagicHeader = values[1],
                    cookieReplyMagicHeader = values[2],
                    transportMagicHeader = values[3],
                )
            }
        }
    }

    @Test
    fun `parser rejects invalid AWG relationships and wraps validation cause`() {
        val invalid = WarpConfParser.parse(
            """
            [Interface]
            PrivateKey = key
            Address = 10.0.0.2
            Jmin = 201
            Jmax = 200
            [Peer]
            PublicKey = peer
            Endpoint = host:2408
            """.trimIndent(),
        )

        assertTrue(invalid.isFailure)
        assertTrue(invalid.exceptionOrNull()!!.message!!.contains("WireGuard conf parse"))
        assertTrue(invalid.exceptionOrNull()!!.cause is IllegalArgumentException)
    }

    @Test
    fun `parser trims section key casing and uses the last duplicate value`() {
        val parsed = WarpConfParser.parse(
            """
            [interface]
             PrivateKey = first
            PRIVATEKEY = second
            Address = 10.0.0.2, 10.0.0.3, 2001:db8::1, 2001:db8::2
            [peer]
            PublicKey = peer
            Endpoint = host:2408
            AllowedIPs = 10.0.0.0/8, , ::/0
            """.trimIndent(),
        ).getOrThrow()

        assertEquals("second", parsed.privateKey)
        assertEquals("10.0.0.2/32", parsed.interfaceAddressV4)
        assertEquals("2001:db8::1/128", parsed.interfaceAddressV6)
        assertEquals(listOf("10.0.0.0/8", "::/0"), parsed.allowedIps)
    }

    @Test
    fun `warp configuration string redacts every private secret field`() {
        val rendered = WarpConfig(
            privateKey = "private-secret",
            publicKey = "public-value",
            peerPublicKey = "0123456789peer-secret",
            peerEndpoint = "host.example:2408",
            interfaceAddressV4 = "10.0.0.2/32",
            interfaceAddressV6 = "2001:db8::2/128",
            accountLicense = "license-secret",
        ).toString()

        assertFalse(rendered.contains("private-secret"))
        assertFalse(rendered.contains("peer-secret"))
        assertFalse(rendered.contains("license-secret"))
        assertFalse(rendered.contains("2001:db8::2"))
        assertTrue(rendered.contains("public-value"))
        assertTrue(rendered.contains("host.example:2408"))
    }

    @Test
    fun `slot values retain raw ini and endpoint list through copy`() {
        val original = WarpConfigSlot(
            id = "slot-a",
            name = "Primary",
            config = WarpConfig(
                privateKey = "key",
                peerPublicKey = "peer",
                peerEndpoint = "host:2408",
                interfaceAddressV4 = "10.0.0.2/32",
                interfaceAddressV6 = "",
            ),
            rawIniOverride = "[Peer]",
            endpointList = listOf("a:1", "b:2"),
        )
        val changed = original.copy(isActive = true)

        assertNotEquals(original, changed)
        assertEquals("[Peer]", changed.rawIniOverride)
        assertEquals(listOf("a:1", "b:2"), changed.endpointList)
    }
}
