package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.WindowsTransferableEgressGuard
import ru.ozero.desktop.vpn.routing.WindowsTransferableRouteLease

internal interface WindowsHevServiceProcess : AutoCloseable {
    fun isAlive(): Boolean
    fun awaitExit(timeoutMillis: Long): Boolean
    fun exitCodeOrNull(): Int?
    fun diagnosticTail(): String = ""
}

internal fun interface WindowsHevTunnelBackend {
    fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev): WindowsHevServiceProcess
    fun recoverBeforeNetworkRestoration() = Unit
}

internal class WindowsHevStartFailure(
    val retainedProcess: WindowsHevServiceProcess,
    cause: Throwable,
) : IllegalStateException("HEV startup failed and its service process remains owned", cause)

internal class HevTransferResource(
    private val process: WindowsHevServiceProcess,
    private val routes: WindowsTransferableRouteLease,
) : AutoCloseable {
    private var processClosed = false
    private var detached: WindowsTransferableEgressGuard? = null
    private var closed = false

    fun transfer(): WindowsTransferableEgressGuard {
        check(!closed) { "HEV resource is closed" }
        val guard = detached ?: routes.transferGuard().also { detached = it }
        if (!processClosed) {
            process.close()
            processClosed = true
        }
        return guard
    }

    override fun close() {
        if (closed) return
        if (!processClosed) {
            process.close()
            processClosed = true
        }
        val guard = detached
        if (guard == null) routes.close() else guard.close()
        closed = true
    }
}
