package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import ru.ozero.desktop.vpn.windows.WindowsPreparedScopedPermit

/** A prepared session stays reachable even if the native filter installation partially fails. */
internal class WindowsDirectWfpPermit(
    private val prepare: (WindowsEgressGuard.UnderlayFlow) -> WindowsPreparedScopedPermit =
        WindowsEgressGuard::prepareUnderlayFlow,
) : WindowsDirectPermit {
    private var prepared: WindowsPreparedScopedPermit? = null
    private var attempted = false
    private var closed = false

    @Synchronized
    override fun install(socket: WindowsDirectBoundSocket) {
        check(!closed && !attempted) { "Direct WFP permit has already been used" }
        attempted = true
        val owner = prepare(socket.flow)
        prepared = owner
        owner.install()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        prepared?.close()
        prepared = null
        closed = true
    }
}
