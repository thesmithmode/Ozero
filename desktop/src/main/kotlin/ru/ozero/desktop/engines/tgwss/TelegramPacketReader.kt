package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class TelegramPacketReader(
    private val input: DataInputStream,
    header: ByteArray,
) {
    private val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
    }
    private val marker = cipher.update(header)[56].toInt() and 0xff

    fun readPacket(): ByteArray? {
        val first = input.read()
        if (first < 0) return null
        val firstPlain = cipher.update(byteArrayOf(first.toByte()))[0]
        // Decrypt the prefix only to determine the frame length. The WSS relay must receive the
        // original obfuscated MTProto bytes, including this first byte.
        val prefix = byteArrayOf(first.toByte())
        val firstPlainUnsigned = firstPlain.toInt() and 0xff
        val lengthHeader = when (marker) {
            0xef -> if ((firstPlainUnsigned and 0x7f) == 0x7f) 4 else 1
            0xee, 0xdd -> 4
            else -> throw IOException("Unsupported MTProto transport")
        }
        val tail = ByteArray(lengthHeader - 1).also { input.readFully(it) }
        val plain = if (tail.isEmpty()) ByteArray(0) else cipher.update(tail)
        val length = when (marker) {
            0xef -> if (lengthHeader == 1) {
                (firstPlainUnsigned and 0x7f) * 4
            } else {
                val words = (plain[0].toInt() and 0xff) or
                    ((plain[1].toInt() and 0xff) shl 8) or
                    ((plain[2].toInt() and 0xff) shl 16)
                words * 4
            }
            else -> {
                firstPlainUnsigned or
                    ((plain[0].toInt() and 0xff) shl 8) or
                    ((plain[1].toInt() and 0xff) shl 16) or
                    ((plain[2].toInt() and 0x7f) shl 24)
            }
        }
        if (length !in 1..MAX_PAYLOAD) throw IOException("Invalid MTProto packet length")
        val payload = ByteArray(length).also { input.readFully(it) }
        cipher.update(payload)
        return prefix + tail + payload
    }

    private companion object {
        const val MAX_PAYLOAD = 4 * 1024 * 1024
    }
}
