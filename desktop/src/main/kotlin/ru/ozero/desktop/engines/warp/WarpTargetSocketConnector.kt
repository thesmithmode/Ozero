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
        var failure: Throwable? = null
        if (!socketClosed) {
            try {
                socket.close()
                socketClosed = true
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        if (!leaseClosed) {
            try {
                lease?.close()
                leaseClosed = true
            } catch (caught: Throwable) {
                val primary = failure
                if (primary == null) {
                    failure = caught
                } else if (primary !== caught) {
                    primary.addSuppressed(caught)
                }
            }
        }
        failure?.let { throw it }
    }
}
