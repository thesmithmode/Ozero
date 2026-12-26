package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Retains failed flow cleanup and revokes admission before any route or WFP teardown. */
internal class WindowsDirectFlowRegistry(
    private val openPipe: (WindowsPipeCaller, UUID) -> WindowsPacketPipeSession,
    private val openSocket: (String, Int, WindowsDirectTransport) -> WindowsDirectDuplexSocket =
        WindowsDirectSocket::open,
    private val permit: () -> WindowsDirectPermit = { WindowsDirectWfpPermit() },
) {
    private class Entry(val caller: WindowsPipeCaller, val routeId: UUID, val id: UUID) {
        val allowed = AtomicBoolean(true)
        var resource: AutoCloseable? = null
        var starting = true
        var closing = false
    }

    private val entries = mutableMapOf<UUID, Entry>()
    private val state = java.lang.Object()

    fun start(
        caller: WindowsPipeCaller,
        routeId: UUID,
        flowId: UUID,
        address: String,
        port: Int,
        transport: WindowsDirectTransport,
        authorized: (Boolean) -> Boolean,
    ) {
        caller.requireInteractiveLocal()
        require(port in 1..65_535 && authorized(false)) { "Direct flow is not authorized" }
        val entry = synchronized(state) {
            check(entries.size < MAX_FLOWS && flowId !in entries) { "Direct flow capacity is exhausted" }
            Entry(caller, routeId, flowId).also { entries[flowId] = it }
        }
        try {
            val pipe = openPipe(caller, flowId)
            val ready = AtomicBoolean(false)
            val flow = WindowsDirectFlow(
                caller, flowId, transport, pipe,
                authorized = { entry.allowed.get() && authorized(ready.get()) },
                onReady = { ready.set(true) },
                openSocket = { openSocket(address, port, transport) },
                preparePermit = permit,
            )
            synchronized(state) {
                entry.resource = flow
            }
            flow.start { runCatching { retire(entry) } }
            synchronized(state) {
                entry.starting = false
                state.notifyAll()
            }
        } catch (failure: Throwable) {
            synchronized(state) {
                entry.resource = when (failure) {
                    is WindowsPacketStartFailure -> failure.retained
                    is WindowsPacketListenerStartFailure -> failure.retained
                    else -> entry.resource
                }
                entry.starting = false
                state.notifyAll()
            }
            try {
                retire(entry)
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    fun stop(caller: WindowsPipeCaller, routeId: UUID, flowId: UUID) {
        val entry = synchronized(state) {
            val existing = entries[flowId] ?: return
            require(existing.caller == caller && existing.routeId == routeId) { "Direct flow ownership mismatch" }
            existing
        }
        retire(entry)
    }

    fun stopRoute(routeId: UUID) {
        val owned = synchronized(state) {
            entries.values.filter { it.routeId == routeId }.onEach { it.allowed.set(false) }
        }
        closeWindowsDirectFlows(owned.map { entry -> { retire(entry) } })
    }

    private fun retire(entry: Entry) {
        synchronized(state) {
            entry.allowed.set(false)
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(7)
            while (entries[entry.id] === entry && (entry.starting || entry.closing)) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Direct flow cleanup is still in progress" }
                val millis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)
                state.wait(millis)
            }
            if (entries[entry.id] !== entry) return
            entry.closing = true
        }
        try {
            entry.resource?.close()
            synchronized(state) {
                entries.remove(entry.id, entry)
                state.notifyAll()
            }
        } catch (failure: Throwable) {
            synchronized(state) {
                entry.closing = false
                state.notifyAll()
            }
            throw failure
        }
    }

    private companion object {
        const val MAX_FLOWS = 64
    }
}

internal fun closeWindowsDirectFlows(close: List<() -> Unit>) {
    var failure: Throwable? = null
    close.forEach { action ->
        try {
            action()
        } catch (error: Throwable) {
            if (failure == null) {
                failure = error
            } else if (failure !== error) {
                failure?.addSuppressed(error)
            }
        }
    }
    failure?.let { throw it }
}
