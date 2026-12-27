package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.InetAddress

internal object WarpSocksAddressCodec {
    fun readAddress(input: DataInputStream, type: Int): Pair<String, ByteArray>? {
        return when (type) {
            SOCKS_IPV4, SOCKS_IPV6 -> {
                val bytes = ByteArray(if (type == SOCKS_IPV4) 4 else 16).also(input::readFully)
                InetAddress.getByAddress(bytes).hostAddress to (byteArrayOf(type.toByte()) + bytes)
            }
            SOCKS_DOMAIN -> {
                val size = input.readUnsignedByte()
                if (size !in 1..MAX_DOMAIN_BYTES) return null
                val bytes = ByteArray(size).also(input::readFully)
                val host = bytes.toString(Charsets.US_ASCII)
                if (!isValidHost(host)) return null
                host.lowercase() to (byteArrayOf(type.toByte(), size.toByte()) + bytes)
            }
            else -> null
        }
    }

    fun decodeUdpRequest(frame: ByteArray): WarpSocksUdpRequest? {
        // A one-byte domain needs only eight header bytes, less than an IPv4 destination.
        if (frame.size < UDP_HEADER_MIN_BYTES ||
            frame[0] != 0.toByte() ||
            frame[1] != 0.toByte() ||
            frame[2] != 0.toByte()
        ) {
            return null
        }
        val input = DataInputStream(frame.inputStream(3, frame.size - 3))
        return try {
            val (host, encodedAddress) = readAddress(input, input.readUnsignedByte()) ?: return null
            val port = input.readUnsignedShort()
            if (port == 0) return null
            WarpSocksUdpRequest(
                host, port, encodedAddress, frame.copyOfRange(frame.size - input.available(), frame.size),
            )
        } catch (_: java.io.EOFException) {
            null
        }
    }

    private fun isValidHost(value: String): Boolean =
        value.split('.').all { label ->
            label.length in 1..63 &&
                label.first().isLetterOrDigit() &&
                label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }

    private const val SOCKS_IPV4 = 1
    private const val SOCKS_DOMAIN = 3
    private const val SOCKS_IPV6 = 4
    private const val MAX_DOMAIN_BYTES = 253
    private const val UDP_HEADER_MIN_BYTES = 8
}
