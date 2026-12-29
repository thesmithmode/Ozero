package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

internal data class WarpSocksRequest(val command: Int, val host: String, val port: Int, val address: ByteArray)

internal class WarpRoutedSocksProtocol(
    private val credentials: WarpRoutedSocksCredentials,
    private val closed: AtomicBoolean,
) {
    fun endpoint(port: Int) = WarpRoutedSocksEndpoint("127.0.0.1", port, credentials.username, credentials.password)

    fun negotiate(input: DataInputStream, output: OutputStream): WarpSocksRequest? {
        if (input.readUnsignedByte() != SOCKS_VERSION) return null
        val methodCount = input.readUnsignedByte()
        if (methodCount !in 1..MAX_AUTH_METHODS) return null
        val methods = ByteArray(methodCount).also(input::readFully)
        val acceptsPasswordAuth = methods.any { it.toInt() == USERNAME_PASSWORD }
        output.write(
            byteArrayOf(
                SOCKS_VERSION.toByte(),
                if (acceptsPasswordAuth) USERNAME_PASSWORD.toByte() else NO_ACCEPTABLE.toByte(),
            )
        )
        output.flush()
        if (!acceptsPasswordAuth || !authenticate(input, output)) return null
        return readRequest(input, output)
    }

    private fun authenticate(input: DataInputStream, output: OutputStream): Boolean {
        if (input.readUnsignedByte() != AUTH_VERSION) return false
        val usernameLength = input.readUnsignedByte()
        if (usernameLength !in 1..MAX_SOCKS_CREDENTIAL_BYTES) return false
        val username = ByteArray(usernameLength)
        try {
            input.readFully(username)
            val passwordLength = input.readUnsignedByte()
            if (passwordLength !in 1..MAX_SOCKS_CREDENTIAL_BYTES) return false
            val password = ByteArray(passwordLength)
            try {
                input.readFully(password)
                return synchronized(credentials) {
                    val valid = !closed.get() && credentials.matches(username, password)
                    val accepted = valid && !closed.get()
                    output.write(
                        byteArrayOf(
                            AUTH_VERSION.toByte(),
                            if (accepted) AUTH_SUCCESS.toByte() else AUTH_FAILURE.toByte(),
                        )
                    )
                    output.flush()
                    accepted
                }
            } finally {
                password.fill(0)
            }
        } finally {
            username.fill(0)
        }
    }

    private fun readRequest(input: DataInputStream, output: OutputStream): WarpSocksRequest? {
        if (input.readUnsignedByte() != SOCKS_VERSION) return null
        val command = input.readUnsignedByte()
        if (input.readUnsignedByte() != 0) return null
        val type = input.readUnsignedByte()
        if (command != SOCKS_CONNECT && command != SOCKS_UDP_ASSOCIATE) {
            reply(output, SOCKS_COMMAND_UNSUPPORTED)
            return null
        }
        val address = WarpSocksAddressCodec.readAddress(input, type) ?: run {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return null
        }
        val port = input.readUnsignedShort()
        if (port == 0 && command == SOCKS_CONNECT) {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return null
        }
        return WarpSocksRequest(command, address.first, port, address.second)
    }

    companion object {
        fun reply(output: OutputStream, status: Int) {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), status.toByte(), 0, SOCKS_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
            output.flush()
        }

        fun validUdpClientRequest(client: Socket, request: WarpSocksRequest): Boolean {
            if (request.port == 0) return true
            if (!isIpLiteral(request.host)) return false
            val address = runCatching { InetAddress.getByName(request.host) }.getOrNull() ?: return false
            return address.isAnyLocalAddress || sameWarpSocksAddress(address, client.inetAddress)
        }

        fun isIpLiteral(value: String): Boolean = value.all { it.isDigit() || it == '.' } || ':' in value

        private const val SOCKS_VERSION = 5
        private const val USERNAME_PASSWORD = 2
        private const val AUTH_VERSION = 1
        private const val AUTH_SUCCESS = 0
        private const val AUTH_FAILURE = 1
        private const val NO_ACCEPTABLE = 0xff
        private const val SOCKS_CONNECT = 1
        private const val SOCKS_UDP_ASSOCIATE = 3
        private const val SOCKS_IPV4 = 1
        private const val SOCKS_COMMAND_UNSUPPORTED = 7
        private const val SOCKS_ADDRESS_UNSUPPORTED = 8
        private const val MAX_AUTH_METHODS = 32
        private const val MAX_SOCKS_CREDENTIAL_BYTES = 255
    }
}
