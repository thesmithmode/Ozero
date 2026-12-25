package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.nio.channels.SocketChannel
import javax.net.SocketFactory
import ru.ozero.desktop.vpn.routing.RouteInputs

/** Makes OkHttp CONNECT sockets through the authenticated WARP SOCKS endpoint. */
internal class WarpSocksSocketFactory(
    private val proxyPort: Int,
    private val username: String,
    private val password: String,
    private val handshakeTimeoutMillis: Int? = null,
    private val remoteDestinationDomain: String? = null,
) : SocketFactory() {
    init {
        require(proxyPort in 1..65_535)
        require(username.matches(Regex("[A-Za-z0-9_-]{1,255}")))
        require(password.matches(Regex("[A-Za-z0-9_-]{1,255}")))
        require(handshakeTimeoutMillis == null || handshakeTimeoutMillis > 0)
    }

    override fun createSocket(): Socket =
        AuthenticatedWarpSocksSocket(proxyPort, username, password, handshakeTimeoutMillis, remoteDestinationDomain)

    override fun createSocket(host: String, port: Int): Socket {
        // Never resolve a hostname on the physical network. Scoped WARP rejects domain
        // destinations, so callers must resolve names through their secure DNS path.
        val literal = runCatching { RouteInputs.ip(host).literal }.getOrNull()
        val destination = if (literal == null) {
            InetSocketAddress.createUnresolved(host, port)
        } else {
            InetSocketAddress(InetAddress.getByName(literal), port)
        }
        return connect(destination)
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
        if (localPort != 0 || !localHost.isAnyLocalAddress) {
            throw IOException("WARP SOCKS sockets do not support caller-selected local bindings")
        }
        return createSocket(host, port)
    }

    override fun createSocket(host: InetAddress, port: Int): Socket = connect(InetSocketAddress(host, port))

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket {
        if (localPort != 0 || !localHost.isAnyLocalAddress) {
            throw IOException("WARP SOCKS sockets do not support caller-selected local bindings")
        }
        return createSocket(host, port)
    }

    private fun connect(destination: InetSocketAddress): Socket = createSocket().also { socket ->
        try {
            socket.connect(destination, CONNECT_TIMEOUT_MS)
        } catch (failure: Throwable) {
            runCatching { socket.close() }
            throw failure
        }
    }

    private class AuthenticatedWarpSocksSocket(
        private val proxyPort: Int,
        private val username: String,
        private val password: String,
        private val handshakeTimeoutMillis: Int?,
        private val remoteDestinationDomain: String?,
    ) : Socket() {
        @Volatile private var delegate: Socket? = null
        private val connecting = mutableSetOf<Socket>()

        @Volatile private var closed = false
        private var soTimeout = 0
        private var tcpNoDelay = false
        private var keepAlive = false

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            if (endpoint !is InetSocketAddress || endpoint.port !in 1..65_535) {
                throw IOException("WARP SOCKS requires a valid destination socket address")
            }
            val proxy = synchronized(this) {
                if (delegate != null || closed) {
                    throw IOException("WARP SOCKS socket cannot be reconnected")
                }
                Socket().also { connecting.add(it) }
            }
            try {
                val connectTimeout = if (timeout == 0) CONNECT_TIMEOUT_MS else minOf(timeout, CONNECT_TIMEOUT_MS)
                proxy.connect(InetSocketAddress(LOOPBACK, proxyPort), connectTimeout)
                proxy.soTimeout = handshakeTimeoutMillis?.let { minOf(it, connectTimeout) } ?: HANDSHAKE_TIMEOUT_MS
                val input = DataInputStream(proxy.getInputStream())
                val output = proxy.getOutputStream()
                authenticate(input, output)
                val destination = remoteDestinationDomain?.let { InetSocketAddress.createUnresolved(it, endpoint.port) }
                    ?: endpoint
                output.write(connectRequest(destination))
                output.flush()
                val response = readReply(input)
                if (response != SOCKS_OK) throw ConnectException("WARP SOCKS connect failed with status $response")
                proxy.soTimeout = soTimeout
                proxy.tcpNoDelay = tcpNoDelay
                proxy.keepAlive = keepAlive
                synchronized(this) {
                    if (closed || delegate != null) throw IOException("WARP SOCKS socket closed during connect")
                    delegate = proxy
                }
            } catch (failure: Throwable) {
                runCatching { proxy.close() }
                if (closed) throw IOException("WARP SOCKS socket closed during connect", failure)
                if (failure is IOException) throw failure
                throw IOException("Could not connect through authenticated WARP SOCKS", failure)
            } finally {
                synchronized(this) { connecting.remove(proxy) }
            }
        }

        private fun authenticate(input: DataInputStream, output: java.io.OutputStream) {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), 1, USERNAME_PASSWORD.toByte()))
            output.flush()
            if (input.readUnsignedByte() != SOCKS_VERSION || input.readUnsignedByte() != USERNAME_PASSWORD) {
                throw IOException("WARP SOCKS does not offer username/password authentication")
            }
            val user = username.toByteArray(Charsets.US_ASCII)
            val pass = password.toByteArray(Charsets.US_ASCII)
            output.write(
                byteArrayOf(AUTH_VERSION.toByte(), user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass
            )
            output.flush()
            if (input.readUnsignedByte() != AUTH_VERSION || input.readUnsignedByte() != AUTH_SUCCESS) {
                throw IOException("WARP SOCKS rejected per-session credentials")
            }
        }

        private fun connectRequest(endpoint: InetSocketAddress): ByteArray {
            val address = endpoint.address
            val hostBytes: ByteArray
            val type: Int
            if (address is Inet4Address) {
                type = IPV4
                hostBytes = address.address
            } else if (address is Inet6Address) {
                type = IPV6
                hostBytes = address.address
            } else {
                val hostname = endpoint.hostString
                val ascii = try {
                    java.net.IDN.toASCII(hostname, java.net.IDN.USE_STD3_ASCII_RULES)
                } catch (_: IllegalArgumentException) {
                    throw UnknownHostException("Invalid WARP SOCKS destination name")
                }
                val bytes = ascii.toByteArray(Charsets.US_ASCII)
                if (bytes.isEmpty() ||
                    bytes.size > MAX_DOMAIN_BYTES
                ) {
                    throw UnknownHostException("WARP SOCKS name is too long")
                }
                type = DOMAIN
                hostBytes = byteArrayOf(bytes.size.toByte()) + bytes
            }
            return byteArrayOf(SOCKS_VERSION.toByte(), CONNECT.toByte(), 0, type.toByte()) +
                hostBytes + byteArrayOf((endpoint.port shr 8).toByte(), endpoint.port.toByte())
        }

        private fun readReply(input: DataInputStream): Int {
            if (input.readUnsignedByte() != SOCKS_VERSION) throw IOException("Invalid WARP SOCKS response version")
            val status = input.readUnsignedByte()
            if (input.readUnsignedByte() != 0) throw IOException("Invalid WARP SOCKS response RSV")
            when (input.readUnsignedByte()) {
                IPV4 -> input.skipFully(4)
                IPV6 -> input.skipFully(16)
                DOMAIN -> input.skipFully(input.readUnsignedByte())
                else -> throw IOException("Invalid WARP SOCKS response address type")
            }
            input.readUnsignedShort()
            return status
        }

        override fun getInputStream() = connected().getInputStream()
        override fun getOutputStream() = connected().getOutputStream()

        override fun close() {
            val current = synchronized(this) {
                if (closed) return
                closed = true
                (connecting + listOfNotNull(delegate)).also { connecting.clear() }
            }
            current.forEach { runCatching { it.close() } }
        }

        override fun isConnected(): Boolean = delegate?.isConnected == true
        override fun isBound(): Boolean = delegate?.isBound == true
        override fun isClosed(): Boolean = closed || delegate?.isClosed == true
        override fun isInputShutdown(): Boolean = delegate?.isInputShutdown == true
        override fun isOutputShutdown(): Boolean = delegate?.isOutputShutdown == true
        override fun shutdownInput() = connected().shutdownInput()
        override fun shutdownOutput() = connected().shutdownOutput()
        override fun getInetAddress(): InetAddress? = delegate?.inetAddress
        override fun getPort(): Int = delegate?.port ?: 0
        override fun getLocalAddress(): InetAddress = delegate?.localAddress ?: InetAddress.getLoopbackAddress()
        override fun getLocalPort(): Int = delegate?.localPort ?: -1
        override fun getRemoteSocketAddress(): SocketAddress? = delegate?.remoteSocketAddress
        override fun getLocalSocketAddress(): SocketAddress? = delegate?.localSocketAddress
        override fun setSoTimeout(timeout: Int) {
            require(timeout >= 0)
            soTimeout = timeout
            delegate?.soTimeout = timeout
        }
        override fun getSoTimeout(): Int = delegate?.soTimeout ?: soTimeout
        override fun setTcpNoDelay(on: Boolean) {
            tcpNoDelay = on
            delegate?.tcpNoDelay = on
        }
        override fun getTcpNoDelay(): Boolean = delegate?.tcpNoDelay ?: tcpNoDelay
        override fun setKeepAlive(on: Boolean) {
            keepAlive = on
            delegate?.keepAlive = on
        }
        override fun getKeepAlive(): Boolean = delegate?.keepAlive ?: keepAlive
        override fun getChannel(): SocketChannel? = delegate?.channel

        private fun connected(): Socket = delegate ?: throw IOException("WARP SOCKS socket is not connected")
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val MAX_DOMAIN_BYTES = 253
        const val SOCKS_VERSION = 5
        const val AUTH_VERSION = 1
        const val USERNAME_PASSWORD = 2
        const val AUTH_SUCCESS = 0
        const val CONNECT = 1
        const val SOCKS_OK = 0
        const val IPV4 = 1
        const val DOMAIN = 3
        const val IPV6 = 4
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}

private fun DataInputStream.skipFully(size: Int) {
    if (size < 0) throw IOException("Invalid WARP SOCKS response address length")
    val buffer = ByteArray(size)
    readFully(buffer)
}
