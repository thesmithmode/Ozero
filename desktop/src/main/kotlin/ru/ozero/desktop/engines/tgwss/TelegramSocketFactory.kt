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
