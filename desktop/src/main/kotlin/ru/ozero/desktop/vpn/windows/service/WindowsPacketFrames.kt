package ru.ozero.desktop.vpn.windows.service

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import ru.ozero.desktop.vpn.windows.WintunConfig

/** Length-delimited layer-3 packets for the broker's authenticated data connection. */
internal object WindowsPacketFrames {
    /** EOF is allowed only before a new frame; truncated frames are errors. */
    fun read(input: DataInputStream): ByteArray? {
        val first = input.read()
        if (first < 0) return null
        val length = try {
            (first shl 24) or (input.readUnsignedByte() shl 16) or
                (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
        } catch (failure: EOFException) {
            throw IOException("Truncated packet frame header", failure)
        }
        if (length !in 1..WintunConfig.MAX_IP_PACKET_SIZE) throw IOException("Invalid packet frame length")
        val packet = ByteArray(length)
        try {
            input.readFully(packet)
        } catch (failure: EOFException) {
            throw IOException("Truncated packet frame", failure)
        }
        validate(packet)
        return packet
    }

    fun write(output: DataOutputStream, packet: ByteArray) {
        validate(packet)
        output.writeInt(packet.size)
        output.write(packet)
    }

    fun validate(packet: ByteArray) {
        if (packet.isEmpty() || packet.size > WintunConfig.MAX_IP_PACKET_SIZE) {
            throw IOException("Invalid packet frame length")
        }
        val version = (packet[0].toInt() and 0xff) ushr 4
        val valid = when (version) {
            4 -> {
                val headerLength = (packet[0].toInt() and 0x0f) * 4
                val validHeader = packet.size >= 20 && headerLength >= 20 && headerLength <= packet.size
                validHeader && unsignedShort(packet, 2) == packet.size
            }
            6 -> packet.size >= 40 && unsignedShort(packet, 4) + 40 == packet.size
            else -> false
        }
        if (!valid) throw IOException("Invalid IP packet frame")
    }

    private fun unsignedShort(packet: ByteArray, offset: Int): Int =
        ((packet[offset].toInt() and 0xff) shl 8) or (packet[offset + 1].toInt() and 0xff)
}
