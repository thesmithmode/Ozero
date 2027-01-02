package ru.ozero.desktop.engines.singbox

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

/** One controlled exchange. Reserve the source before the child can emit any log for it. */
internal class SingboxExchange : AutoCloseable {
    private lateinit var socket: Socket
    private lateinit var complete: (Boolean) -> Unit

    fun reserve(routes: DesktopSingboxRoutes, socksPort: Int) {
        check(!::socket.isInitialized)
        val listener = InetSocketAddress("127.0.0.1", socksPort)
        socket = Socket(Proxy(Proxy.Type.SOCKS, listener))
        socket.bind(InetSocketAddress(listener.address, 0))
        if (socket.localPort == socksPort) {
            socket.use {
                socket = Socket(Proxy(Proxy.Type.SOCKS, listener))
                socket.bind(InetSocketAddress(listener.address, 0))
            }
        }
        complete = routes.trackResponse(socket.localPort)
    }

    fun exchange(destination: InetSocketAddress, request: ByteArray, timeoutMillis: Int): ByteArray {
        require(timeoutMillis > 0)
        return socket.use {
            var received = false
            try {
                socket.soTimeout = timeoutMillis
                socket.connect(destination, timeoutMillis)
                socket.getOutputStream().write(request)
                val data = socket.getInputStream().readNBytes(MAX_RESPONSE_BYTES + 1)
                check(data.size <= MAX_RESPONSE_BYTES) { "Probe response too large" }
                received = data.isNotEmpty()
                data
            } finally {
                complete(received)
            }
        }
    }

    override fun close() {
        if (::socket.isInitialized) socket.close()
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 65_536
    }
}
