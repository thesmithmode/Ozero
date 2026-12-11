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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class TelegramProtocolBranchMatrixTest {
    @Test
    fun `SOCKS reader reports truncated negotiation frames after accepting no auth`() {
        val cases = listOf(
            byteArrayOf(5, 2, 0) to byteArrayOf(),
            byteArrayOf(5, 1, 0, 5) to byteArrayOf(5, 0),
            byteArrayOf(5, 1, 0, 5, 1, 0, 1, 192.toByte(), 0, 2) to byteArrayOf(5, 0),
            byteArrayOf(5, 1, 0, 5, 1, 0, 1, 192.toByte(), 0, 2, 1, 0x01) to byteArrayOf(5, 0),
        )

        cases.forEach { (bytes, expectedReply) ->
            val output = ByteArrayOutputStream()

            assertThrows(EOFException::class.java) {
                TelegramSocks.readRequest(input(bytes), output, fullTunnel = true)
            }
            assertArrayEquals(expectedReply, output.toByteArray())
        }
    }

    @Test
    fun `SOCKS reader applies mode-specific address and command rejection replies`() {
        val nonFullTunnelDomain = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(byteArrayOf(5, 1, 0, 5, 1, 0, 3)),
                nonFullTunnelDomain,
                fullTunnel = false,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0) + replyBytes(8), nonFullTunnelDomain.toByteArray())

        val nonFullTunnelIpv6 = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(byteArrayOf(5, 1, 0, 5, 1, 0, 4)),
                nonFullTunnelIpv6,
                fullTunnel = false,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0) + replyBytes(8), nonFullTunnelIpv6.toByteArray())

        val unsupportedCommand = ByteArrayOutputStream()
        assertNull(
            TelegramSocks.readRequest(
                input(byteArrayOf(5, 1, 0, 5, 2, 0, 1)),
                unsupportedCommand,
                fullTunnel = true,
            ),
        )
        assertArrayEquals(byteArrayOf(5, 0) + replyBytes(7), unsupportedCommand.toByteArray())
    }

    @Test
    fun `SOCKS request encoding handles IPv6 and port byte boundaries`() {
        val address = ByteArray(16) { (it * 17).toByte() }
        val request = SocksRequest(1, address, 65_535, 4)

        assertArrayEquals(
            byteArrayOf(5, 1, 0, 4) + address + byteArrayOf(0xff.toByte(), 0xff.toByte()),
            request.encode(),
        )
        assertNull(SocksRequest(1, byteArrayOf(127, 0, 0, 1), 0, 1).telegram)
    }

    @Test
    fun `packet reader detects truncated length headers for every framed marker`() {
        val abridged = encryptedFrame(0xef, byteArrayOf(0x7f, 4))
        assertThrows(EOFException::class.java) {
            TelegramPacketReader(input(abridged.bytes), abridged.header).readPacket()
        }

        listOf(0xee, 0xdd).forEach { marker ->
            val intermediate = encryptedFrame(marker, byteArrayOf(4, 0))
            assertThrows(EOFException::class.java) {
                TelegramPacketReader(input(intermediate.bytes), intermediate.header).readPacket()
            }
        }
    }

    @Test
    fun `packet reader validates intermediate and padded lengths before reading payload`() {
        listOf(0xee, 0xdd).forEach { marker ->
            val zeroLength = encryptedFrame(marker, byteArrayOf(0, 0, 0, 0))
            assertThrows(IOException::class.java) {
                TelegramPacketReader(input(zeroLength.bytes), zeroLength.header).readPacket()
            }

            val oversizedLength = encryptedFrame(marker, byteArrayOf(1, 0, 0, 0x41))
            assertThrows(IOException::class.java) {
                TelegramPacketReader(input(oversizedLength.bytes), oversizedLength.header).readPacket()
            }
        }
    }

    @Test
    fun `packet reader preserves AES stream state across consecutive packets`() {
        val header = packetHeader(0xef)
        val encryptor = packetCipher(header, Cipher.ENCRYPT_MODE)
        encryptor.update(ByteArray(TelegramInit.SIZE))
        val first = byteArrayOf(1, 11, 12, 13, 14)
        val second = byteArrayOf(2, 21, 22, 23, 24, 25, 26, 27, 28)
        val encryptedStream = encryptor.update(first) + encryptor.doFinal(second)
        val reader = TelegramPacketReader(input(encryptedStream), header)

        assertArrayEquals(encryptedStream.copyOfRange(0, first.size), reader.readPacket())
        assertArrayEquals(encryptedStream.copyOfRange(first.size, first.size + second.size), reader.readPacket())
        assertNull(reader.readPacket())
    }

    @Test
    fun `packet reader accepts maximum short abridged length`() {
        val payload = ByteArray(126 * 4) { it.toByte() }
        val clearPacket = byteArrayOf(126) + payload
        val encrypted = encryptedFrame(0xef, clearPacket)

        assertArrayEquals(encrypted.bytes, TelegramPacketReader(input(encrypted.bytes), encrypted.header).readPacket())
    }

    private fun replyBytes(code: Int): ByteArray = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))

    private fun encryptedFrame(marker: Int, clearPacket: ByteArray): EncryptedPacket {
        val header = packetHeader(marker)
        val encryptor = packetCipher(header, Cipher.ENCRYPT_MODE)
        encryptor.update(ByteArray(TelegramInit.SIZE))
        val bytes = encryptor.doFinal(clearPacket)
        return EncryptedPacket(header, bytes)
    }

    private fun packetHeader(marker: Int): ByteArray {
        val header = ByteArray(TelegramInit.SIZE) { (it * 9 + 1).toByte() }
        val stream = packetCipher(header, Cipher.ENCRYPT_MODE).doFinal(ByteArray(TelegramInit.SIZE))
        for (index in 56..59) header[index] = (stream[index].toInt() xor marker).toByte()
        return header
    }

    private fun packetCipher(header: ByteArray, mode: Int): Cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(
            mode,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
    }

    private data class EncryptedPacket(val header: ByteArray, val bytes: ByteArray)
}
