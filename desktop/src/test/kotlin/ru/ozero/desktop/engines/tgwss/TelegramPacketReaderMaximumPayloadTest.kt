package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test

class TelegramPacketReaderMaximumPayloadTest {
    @Test
    fun `accepts the maximum payload for each MTProto framing marker`() {
        val payload = ByteArray(MAX_PAYLOAD) { (it * 31).toByte() }

        listOf(
            0xef to (byteArrayOf(0x7f, 0, 0, 0x10) + payload),
            0xee to (byteArrayOf(0, 0, 0x40, 0) + payload),
            0xdd to (byteArrayOf(0, 0, 0x40, 0) + payload),
        ).forEach { (marker, clearPacket) ->
            val encrypted = encryptPacket(marker, clearPacket)
            assertArrayEquals(
                encrypted.second,
                TelegramPacketReader(input(encrypted.second), encrypted.first).readPacket(),
                "marker=0x${marker.toString(16)}",
            )
        }
    }

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))

    private fun encryptPacket(marker: Int, clearPacket: ByteArray): Pair<ByteArray, ByteArray> {
        val header = ByteArray(TelegramInit.SIZE) { (it * 13 + 7).toByte() }
        val cipher = packetCipher(header, Cipher.ENCRYPT_MODE)
        val stream = cipher.update(ByteArray(TelegramInit.SIZE))
        for (index in 56..59) header[index] = (stream[index].toInt() xor marker).toByte()
        return header to cipher.doFinal(clearPacket)
    }

    private fun packetCipher(header: ByteArray, mode: Int) = Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(
            mode,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
    }

    private companion object {
        const val MAX_PAYLOAD = 4 * 1024 * 1024
    }
}
