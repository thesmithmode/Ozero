package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import ru.ozero.desktop.vpn.core.SocksCredentials

/** SOCKS framing is only used after the caller has verified the local socket owner. */
internal object WindowsDirectSocksProtocol {
    data class DatagramPayload(val address: InetAddress, val port: Int, val bytes: ByteArray)

    fun secret(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return try {
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun authenticate(input: DataInputStream, output: DataOutputStream, credentials: SocksCredentials): Boolean {
        if (input.readUnsignedByte() != 1) return false
        val user = ByteArray(input.readUnsignedByte())
        try {
            input.readFully(user)
            val password = ByteArray(input.readUnsignedByte())
            try {
                input.readFully(password)
                val expectedUser = credentials.username.toByteArray(Charsets.UTF_8)
                val expectedPassword = credentials.password.toByteArray(Charsets.UTF_8)
                val valid = try {
                    MessageDigest.isEqual(user, expectedUser) and MessageDigest.isEqual(password, expectedPassword)
                } finally {
                    expectedUser.fill(0)
                    expectedPassword.fill(0)
                }
                output.write(byteArrayOf(1, (if (valid) 0 else 1).toByte()))
                output.flush()
                return valid
            } finally {
                password.fill(0)
            }
        } finally {
            user.fill(0)
        }
    }

    fun readAddress(input: DataInputStream): InetAddress? {
        val size = when (input.readUnsignedByte()) {
            1 -> 4
            4 -> 16
            else -> return null
        }
        return InetAddress.getByAddress(ByteArray(size).also(input::readFully))
    }

    fun parseDatagram(packet: DatagramPacket, maximum: Int): DatagramPayload? {
        val data = DataInputStream(packet.data.inputStream(packet.offset, packet.length))
        if (data.readUnsignedShort() != 0 || data.readUnsignedByte() != 0) return null
        val address = readAddress(data) ?: return null
        val port = data.readUnsignedShort()
        if (port == 0) return null
        val payload = data.readBytes()
        if (payload.size > maximum) return null
        return DatagramPayload(address, port, payload)
    }

    fun addressHeader(address: InetAddress, port: Int): ByteArray {
        val bytes = address.address
        return byteArrayOf((if (bytes.size == 4) 1 else 4).toByte()) + bytes +
            byteArrayOf((port ushr 8).toByte(), port.toByte())
    }

    fun reply(output: DataOutputStream, loopback: InetAddress, port: Int) {
        output.write(byteArrayOf(5, 0, 0))
        output.write(addressHeader(loopback, port))
        output.flush()
    }
}
