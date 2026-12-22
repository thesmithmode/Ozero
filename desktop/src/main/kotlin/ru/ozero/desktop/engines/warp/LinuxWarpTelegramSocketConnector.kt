package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import ru.ozero.desktop.engines.tgwss.isTelegramWssWarpTarget
import ru.ozero.desktop.vpn.linux.LinuxTelegramUnderlayRelay

/** Pins TGWSS WSS sockets to an exact Telegram route lease on the Linux WARP interface. */
internal class LinuxWarpTelegramSocketConnector internal constructor(
    private val connectSocket: (InetSocketAddress, Int) -> Socket,
    private val closeSession: () -> Unit,
) : WarpTargetSocketConnector {
    @Volatile
    private var closed = false
    private var sessionClosed = false

    constructor(session: LinuxTelegramUnderlayRelay.Session) : this(
        session::connectWarpTarget,
        session::close,
    )

    constructor(parentLeaseId: String, interfaceName: String) : this(
        LinuxTelegramUnderlayRelay().startWarpEgress(parentLeaseId, interfaceName),
    )

    override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection {
        if (closed) throw IOException("Linux WARP Telegram route is closed")
        if (!isTelegramWssWarpTarget(target)) {
            throw IOException("WARP socket connector only permits allowlisted IPv4 TCP/443")
        }
        val socket = connectSocket(target, timeoutMillis)
        if (closed) {
            runCatching(socket::close)
            throw IOException("Linux WARP Telegram route closed during connect")
        }
        return WarpTargetSocketConnection(target, socket)
    }

    @Synchronized
    override fun close() {
        closed = true
        if (sessionClosed) return
        closeSession()
        sessionClosed = true
    }

}
