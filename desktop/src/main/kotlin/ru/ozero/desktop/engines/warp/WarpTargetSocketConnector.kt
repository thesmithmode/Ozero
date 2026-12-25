package ru.ozero.desktop.engines.warp

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.DatagramChannel

internal fun interface WarpTargetSocketConnector : AutoCloseable {
    fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection

    val supportsFullFallback: Boolean get() = false

    fun resolveHostnameOverWarp(host: String): Array<InetAddress> =
        throw java.net.UnknownHostException("Hostname resolution is not available through this scoped WARP connector")

    fun openUdpAssociation(): WarpScopedDatagramAssociation =
        throw UnsupportedOperationException("This scoped WARP connector cannot route UDP")

    override fun close() = Unit
}

internal class WarpScopedDatagramAssociation(
    val controlSocket: Socket,
    val channel: DatagramChannel,
) : AutoCloseable {
    override fun close() {
        try {
            channel.close()
        } finally {
            controlSocket.close()
        }
    }
}

internal class WarpTargetSocketConnection(
    val target: InetSocketAddress,
    val socket: Socket,
    private val perSocketClose: AutoCloseable? = null,
) : AutoCloseable {
    constructor(target: InetSocketAddress, socket: Socket) : this(target, socket, null)

    private var socketClosed = false
    private var perSocketCloseCompleted = perSocketClose == null

    @Synchronized
    override fun close() {
        if (socketClosed && perSocketCloseCompleted) return
        var failure: Throwable? = null
        if (!socketClosed) {
            try {
                socket.close()
                socketClosed = true
            } catch (closeFailure: Throwable) {
                failure = closeFailure
            }
        }
        if (!perSocketCloseCompleted) {
            try {
                perSocketClose?.close()
                perSocketCloseCompleted = true
            } catch (perSocketFailure: Throwable) {
                if (failure == null) failure = perSocketFailure else failure.addSuppressed(perSocketFailure)
            }
        }
        failure?.let { throw it }
    }
}
