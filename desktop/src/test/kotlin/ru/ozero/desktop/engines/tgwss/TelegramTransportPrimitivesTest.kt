package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramTransportPrimitivesTest {
    @Test
    fun `SOCKS negotiation accepts only supported Telegram IPv4 destinations`() {
        val acceptedOutput = ByteArrayOutputStream()
        val accepted = TelegramSocks.negotiate(
            input(
                byteArrayOf(5, 1, 0) + connectRequest(
                    byteArrayOf(149.toByte(), 154.toByte(), 175.toByte(), 50),
                    443,
                ),
            ),
            acceptedOutput,
        )

        assertEquals(TelegramDestination(1, false), accepted)
        assertArrayEquals(byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0), acceptedOutput.toByteArray())

        val rejectedOutput = ByteArrayOutputStream()
        val rejected = TelegramSocks.negotiate(
            input(byteArrayOf(5, 1, 0) + connectRequest(byteArrayOf(192.toByte(), 0, 2, 1), 443)),
            rejectedOutput,
        )

        assertNull(rejected)
        assertArrayEquals(byteArrayOf(5, 0, 5, 2, 0, 1, 0, 0, 0, 0, 0, 0), rejectedOutput.toByteArray())
    }

    @Test
    fun `SOCKS greeting rejects wrong versions and missing no-auth method`() {
        val wrongVersionOutput = ByteArrayOutputStream()
        assertNull(TelegramSocks.readRequest(input(byteArrayOf(4, 1, 0)), wrongVersionOutput, fullTunnel = true))
        assertEquals(0, wrongVersionOutput.size())

        val unsupportedMethodOutput = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(byteArrayOf(5, 2, 2, 3)),
                unsupportedMethodOutput,
                fullTunnel = true,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0xff.toByte()), unsupportedMethodOutput.toByteArray())

        val emptyMethodsOutput = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(byteArrayOf(5, 0)),
                emptyMethodsOutput,
                fullTunnel = true,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0xff.toByte()), emptyMethodsOutput.toByteArray())
    }

    @Test
    fun `SOCKS request rejects malformed headers commands and address types with protocol replies`() {
        val malformedCases = listOf(
            byteArrayOf(5, 1, 0, 4, 1, 0, 1) to 0,
            byteArrayOf(5, 1, 0, 5, 1, 1, 1) to 0,
            byteArrayOf(5, 1, 0, 5, 2, 0, 1) to 7,
            byteArrayOf(5, 1, 0, 5, 3, 0, 1) to 7,
            byteArrayOf(5, 1, 0, 5, 1, 0, 9) to 8,
            byteArrayOf(5, 1, 0, 5, 1, 0, 4) to 8,
            byteArrayOf(5, 1, 0, 5, 1, 0, 3, 0) to 8,
        )

        malformedCases.forEach { (bytes, replyCode) ->
            val output = ByteArrayOutputStream()
            val request = TelegramSocks.readRequest(input(bytes), output, fullTunnel = false)

            assertNull(request)
            val expected = if (replyCode == 0) {
                byteArrayOf(5, 0)
            } else {
                byteArrayOf(5, 0, 5, replyCode.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)
            }
            assertArrayEquals(expected, output.toByteArray())
        }
    }

    @Test
    fun `full-tunnel SOCKS requests parse domain IPv6 and bind forms`() {
        val domain = "example.org".encodeToByteArray()
        val domainOutput = ByteArrayOutputStream()
        val domainRequest = TelegramSocks.readRequest(
            input(byteArrayOf(5, 1, 0) + connectRequest(domain, 8443, type = 3)),
            domainOutput,
            fullTunnel = true,
        )
        assertEquals(1, domainRequest?.command)
        assertArrayEquals(domain, domainRequest?.address)
        assertEquals(8443, domainRequest?.port)
        assertEquals(3, domainRequest?.type)
        assertNull(domainRequest?.telegram)
        assertArrayEquals(byteArrayOf(5, 0), domainOutput.toByteArray())

        val ipv6 = ByteArray(16) { it.toByte() }
        val ipv6Output = ByteArrayOutputStream()
        val ipv6Request = TelegramSocks.readRequest(
            input(byteArrayOf(5, 1, 0) + connectRequest(ipv6, 443, type = 4)),
            ipv6Output,
            fullTunnel = true,
        )
        assertEquals(1, ipv6Request?.command)
        assertArrayEquals(ipv6, ipv6Request?.address)
        assertEquals(443, ipv6Request?.port)
        assertEquals(4, ipv6Request?.type)
        assertArrayEquals(byteArrayOf(5, 0), ipv6Output.toByteArray())

        val emptyDomainOutput = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(byteArrayOf(5, 1, 0, 5, 1, 0, 3, 0)),
                emptyDomainOutput,
                fullTunnel = true,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0, 5, 8, 0, 1, 0, 0, 0, 0, 0, 0), emptyDomainOutput.toByteArray())

        val bindOutput = ByteArrayOutputStream()
        val bindRequest = TelegramSocks.readRequest(
            input(byteArrayOf(5, 1, 0) + connectRequest(byteArrayOf(127, 0, 0, 1), 1080, command = 3)),
            bindOutput,
            fullTunnel = true,
        )
        assertEquals(3, bindRequest?.command)
        assertArrayEquals(byteArrayOf(127, 0, 0, 1), bindRequest?.address)
        assertEquals(1080, bindRequest?.port)
        assertEquals(1, bindRequest?.type)
        assertNull(bindRequest?.telegram)
        assertArrayEquals(byteArrayOf(5, 0), bindOutput.toByteArray())
    }

    @Test
    fun `SOCKS request encoding includes domain length only for domain addresses`() {
        val domain = SocksRequest(1, "vpn.example".encodeToByteArray(), 1080, 3)
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 3, 11) + "vpn.example".encodeToByteArray() + byteArrayOf(4, 56),
            domain.encode(),
        )

        val ipv4 = SocksRequest(1, byteArrayOf(127, 0, 0, 1), 443, 1)
        assertArrayEquals(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 1, 187.toByte()), ipv4.encode())
        assertNull(SocksRequest(3, byteArrayOf(127, 0, 0, 1), 443, 1).telegram)
    }

    @Test
    fun `Telegram init accepts clear or expected data-center markers and rewrites endpoint`() {
        val destination = TelegramDestination(2, false)
        val unbound = initHeader(marker = 0xef, currentDc = 0)
        val rewritten = TelegramInit.prepare(unbound, destination)
        assertTrue(rewritten!!.contentEquals(unbound).not())
        assertEquals(2, clearInitDc(rewritten))

        val alreadyBound = initHeader(marker = 0xee, currentDc = 2)
        val preserved = TelegramInit.prepare(alreadyBound, destination)
        assertTrue(preserved!!.contentEquals(alreadyBound))

        val mediaDestination = TelegramDestination(2, true)
        val mediaHeader = initHeader(marker = 0xdd, currentDc = -2)
        assertEquals(-2, clearInitDc(checkNotNull(TelegramInit.prepare(mediaHeader, mediaDestination))))
    }

    @Test
    fun `Telegram init rejects invalid header size markers marker bytes and data centers`() {
        assertNull(TelegramInit.prepare(ByteArray(TelegramInit.SIZE - 1), TelegramDestination(1, false)))
        assertNull(TelegramInit.prepare(initHeader(marker = 0x44), TelegramDestination(1, false)))
        assertNull(TelegramInit.prepare(initHeader(marker = 0xef, corruptMarker = true), TelegramDestination(1, false)))
        assertNull(TelegramInit.prepare(initHeader(marker = 0xef, currentDc = 5), TelegramDestination(1, false)))
        assertNull(TelegramInit.prepare(initHeader(marker = 0xef, currentDc = 2), TelegramDestination(2, true)))
    }

    @Test
    fun `packet reader supports short and long abridged packet lengths`() {
        val shortPayload = byteArrayOf(10, 20, 30, 40)
        val shortFrame = readEncryptedFrame(marker = 0xef, clearFrame = byteArrayOf(1) + shortPayload)
        val shortReader = TelegramPacketReader(input(shortFrame.frame), shortFrame.header)
        assertArrayEquals(shortFrame.frame, shortReader.readPacket())

        val longPayload = ByteArray(128) { it.toByte() }
        val longFrameBytes = byteArrayOf(0x7f, 32, 0, 0) + longPayload
        val longFrame = readEncryptedFrame(marker = 0xef, clearFrame = longFrameBytes)
        assertArrayEquals(longFrame.frame, TelegramPacketReader(input(longFrame.frame), longFrame.header).readPacket())
    }

    @Test
    fun `packet reader supports intermediate and padded transport lengths`() {
        listOf(0xee, 0xdd).forEach { marker ->
            val clearFrame = byteArrayOf(5, 0, 0, 0) + byteArrayOf(1, 2, 3, 4, 5)
            val encrypted = readEncryptedFrame(marker, clearFrame)
            val reader = TelegramPacketReader(input(encrypted.frame), encrypted.header)

            assertArrayEquals(encrypted.frame, reader.readPacket())
            assertNull(reader.readPacket())
        }
    }

    @Test
    fun `packet reader rejects unsupported markers invalid lengths and truncated payloads`() {
        val unsupported = readEncryptedFrame(marker = 0x44, clearFrame = byteArrayOf(0))
        assertThrows(IOException::class.java) {
            TelegramPacketReader(input(unsupported.frame), unsupported.header).readPacket()
        }

        val zeroLength = readEncryptedFrame(marker = 0xef, clearFrame = byteArrayOf(0))
        assertThrows(IOException::class.java) {
            TelegramPacketReader(input(zeroLength.frame), zeroLength.header).readPacket()
        }

        val oversizedWords = 1_048_577
        val oversizedPrefix = byteArrayOf(
            0x7f,
            oversizedWords.toByte(),
            (oversizedWords shr 8).toByte(),
            (oversizedWords shr 16).toByte(),
        )
        val oversized = readEncryptedFrame(marker = 0xef, clearFrame = oversizedPrefix)
        assertThrows(IOException::class.java) {
            TelegramPacketReader(input(oversized.frame), oversized.header).readPacket()
        }

        val truncated = readEncryptedFrame(marker = 0xef, clearFrame = byteArrayOf(2, 1))
        assertThrows(EOFException::class.java) {
            TelegramPacketReader(input(truncated.frame), truncated.header).readPacket()
        }

        val eof = readEncryptedFrame(marker = 0xef, clearFrame = byteArrayOf(1, 1, 2, 3, 4))
        assertArrayEquals(eof.frame, TelegramPacketReader(input(eof.frame), eof.header).readPacket())
        assertNull(TelegramPacketReader(input(byteArrayOf()), eof.header).readPacket())
    }

    private fun connectRequest(
        address: ByteArray,
        port: Int,
        type: Int = 1,
        command: Int = 1,
    ): ByteArray {
        val length = if (type == 3) byteArrayOf(address.size.toByte()) else byteArrayOf()
        return byteArrayOf(5, command.toByte(), 0, type.toByte()) + length + address +
            byteArrayOf((port shr 8).toByte(), port.toByte())
    }

    private fun input(bytes: ByteArray): DataInputStream = DataInputStream(ByteArrayInputStream(bytes))

    private fun initHeader(marker: Int, currentDc: Int = 0, corruptMarker: Boolean = false): ByteArray {
        val header = ByteArray(TelegramInit.SIZE) { (it * 7 + 3).toByte() }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.doFinal(ByteArray(TelegramInit.SIZE))
        val plain = ByteArray(8) { marker.toByte() }
        plain[4] = currentDc.toByte()
        plain[5] = (currentDc shr 8).toByte()
        if (corruptMarker) plain[3] = 0
        for (index in plain.indices) header[56 + index] = (plain[index].toInt() xor stream[56 + index].toInt()).toByte()
        return header
    }

    private fun clearInitDc(header: ByteArray): Int {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.doFinal(ByteArray(TelegramInit.SIZE))
        val low = (header[60].toInt() xor stream[60].toInt()) and 0xff
        val high = (header[61].toInt() xor stream[61].toInt()) and 0xff
        return (low or (high shl 8)).toShort().toInt()
    }

    private fun readEncryptedFrame(marker: Int, clearFrame: ByteArray): EncryptedFrame {
        val header = ByteArray(TelegramInit.SIZE) { (it * 5 + 9).toByte() }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.update(ByteArray(TelegramInit.SIZE))
        for (index in 56..59) header[index] = (stream[index].toInt() xor marker).toByte()
        val frame = cipher.doFinal(clearFrame)
        return EncryptedFrame(header, frame)
    }

    private data class EncryptedFrame(val header: ByteArray, val frame: ByteArray)
}
