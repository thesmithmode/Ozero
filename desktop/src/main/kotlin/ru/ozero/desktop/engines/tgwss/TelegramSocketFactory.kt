package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

internal class TelegramSocketFactory(
    private val protect: (Socket) -> Boolean,
) : SocketFactory() {
    override fun createSocket(): Socket {
        val socket = Socket()
        try {
            if (!protect(socket)) throw IOException("Outbound socket protection failed")
            return socket
        } catch (failure: Throwable) {
            runCatching { socket.close() }
            throw failure
        }
    }

    override fun createSocket(host: String, port: Int): Socket =
        connect(host, port, null, 0)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connect(host, port, InetSocketAddress(localHost, localPort), localPort)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        connect(host, port, null, 0)

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connect(host, port, InetSocketAddress(localHost, localPort), localPort)

    private fun connect(
        host: String,
        port: Int,
        localAddress: InetSocketAddress?,
        localPort: Int,
    ): Socket = connectSocket(localAddress, localPort) { socket ->
        socket.connect(InetSocketAddress(host, port))
    }

    private fun connect(
        host: InetAddress,
        port: Int,
        localAddress: InetSocketAddress?,
        localPort: Int,
    ): Socket = connectSocket(localAddress, localPort) { socket ->
        socket.connect(InetSocketAddress(host, port))
    }

    private fun connectSocket(
        localAddress: InetSocketAddress?,
        localPort: Int,
        connect: (Socket) -> Unit,
    ): Socket {
        val socket = createSocket()
        try {
            if (localAddress != null || localPort != 0) {
                socket.bind(localAddress ?: InetSocketAddress(localPort))
            }
            connect(socket)
            return socket
        } catch (failure: Throwable) {
            runCatching { socket.close() }
            throw failure
        }
    }
}

internal class TelegramUnderlaySocketFactory(
    private val connectTelegram: (InetSocketAddress, Int) -> Socket,
) : SocketFactory() {
    override fun createSocket(): Socket = TelegramUnderlaySocket(connectTelegram)

    override fun createSocket(host: String, port: Int): Socket = connectSocket(InetSocketAddress(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connectWithLocalBinding(InetSocketAddress(host, port), localHost, localPort)

    override fun createSocket(host: InetAddress, port: Int): Socket = connectSocket(InetSocketAddress(host, port))

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connectWithLocalBinding(InetSocketAddress(host, port), localHost, localPort)

    private fun connectWithLocalBinding(
        destination: InetSocketAddress,
        localHost: InetAddress,
        localPort: Int,
    ): Socket {
        if (localPort != 0 || !localHost.isAnyLocalAddress) {
            throw IOException("TGWSS underlay sockets do not support caller-selected local bindings")
        }
        return connectSocket(destination)
    }

    private fun connectSocket(destination: InetSocketAddress): Socket = createSocket().also { socket ->
        try {
            socket.connect(destination)
        } catch (failure: Throwable) {
            runCatching { socket.close() }
            throw failure
        }
    }
}

private class TelegramUnderlaySocket(
    private val connector: (InetSocketAddress, Int) -> Socket,
) : Socket() {
    @Volatile
    private var delegate: Socket? = null

    @Volatile
    private var closed = false

    private var soTimeout = 0
    private var tcpNoDelay = false
    private var keepAlive = false

    override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
        synchronized(this) {
            if (delegate != null || closed) throw IOException("TGWSS underlay socket cannot be reconnected")
        }
        if (endpoint !is InetSocketAddress || endpoint.isUnresolved) {
            throw IOException("TGWSS underlay requires a resolved socket destination")
        }
        val connectedSocket = connector(endpoint, timeout)
        try {
            connectedSocket.soTimeout = soTimeout
            connectedSocket.tcpNoDelay = tcpNoDelay
            connectedSocket.keepAlive = keepAlive
            synchronized(this) {
                if (delegate != null || closed) throw IOException("TGWSS underlay socket closed during connect")
                delegate = connectedSocket
            }
        } catch (failure: Throwable) {
            runCatching { connectedSocket.close() }
            throw failure
        }
    }

    override fun bind(endpoint: java.net.SocketAddress?) {
        if (endpoint != null) throw IOException("TGWSS underlay sockets do not support caller-selected local bindings")
    }

    override fun getInputStream() = connectedSocket().getInputStream()

    override fun getOutputStream() = connectedSocket().getOutputStream()

    override fun close() {
        val connectedSocket = synchronized(this) {
            if (closed) return
            closed = true
            delegate
        }
        connectedSocket?.close()
    }

    override fun isConnected(): Boolean = delegate?.isConnected == true

    override fun isBound(): Boolean = delegate?.isBound == true

    override fun isClosed(): Boolean = closed || delegate?.isClosed == true

    override fun isInputShutdown(): Boolean = delegate?.isInputShutdown == true

    override fun isOutputShutdown(): Boolean = delegate?.isOutputShutdown == true

    override fun shutdownInput() = connectedSocket().shutdownInput()

    override fun shutdownOutput() = connectedSocket().shutdownOutput()

    override fun getInetAddress(): InetAddress? = delegate?.inetAddress

    override fun getPort(): Int = delegate?.port ?: 0

    override fun getLocalAddress(): InetAddress = delegate?.localAddress ?: InetAddress.getLoopbackAddress()

    override fun getLocalPort(): Int = delegate?.localPort ?: -1

    override fun getRemoteSocketAddress(): java.net.SocketAddress? = delegate?.remoteSocketAddress

    override fun getLocalSocketAddress(): java.net.SocketAddress? = delegate?.localSocketAddress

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

    override fun getChannel(): java.nio.channels.SocketChannel? = delegate?.channel

    private fun connectedSocket(): Socket = delegate ?: throw IOException("TGWSS underlay socket is not connected")
}
