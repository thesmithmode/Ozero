package ru.ozero.desktop.engines.warp

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

internal fun interface WarpTargetSocketConnector {
    @Throws(IOException::class)
    fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection
}

internal class WarpTargetSocketConnection(
    val target: InetSocketAddress,
    val socket: Socket,
    private val lease: AutoCloseable? = null,
) : Closeable {
    private var socketClosed = false
    private var leaseClosed = lease == null

    @Synchronized
    override fun close() {
        if (!socketClosed) {
            socket.close()
            socketClosed = true
        }
        if (!leaseClosed) {
            lease?.close()
            leaseClosed = true
        }
    }
}
