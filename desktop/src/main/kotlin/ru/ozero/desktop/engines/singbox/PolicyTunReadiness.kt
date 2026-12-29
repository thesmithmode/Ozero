package ru.ozero.desktop.engines.singbox

import java.util.concurrent.TimeUnit

internal object PolicyTunReadiness {
    fun awaitInterface(
        name: String,
        process: PolicyTunProcess,
        interfaceProbe: PolicyTunInterfaceProbe,
        startupTimeoutMillis: Long,
        pollIntervalMillis: Long,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis)
        while (System.nanoTime() < deadline) {
            if (process.state() !is PolicyTunProcess.State.Running) return false
            if (interfaceProbe.isReady(name)) return true
            try {
                TimeUnit.MILLISECONDS.sleep(pollIntervalMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return interfaceProbe.isReady(name)
    }
}
