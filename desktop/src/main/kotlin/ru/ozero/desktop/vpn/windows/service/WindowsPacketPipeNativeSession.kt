package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import java.io.DataInputStream
import java.io.DataOutputStream
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.ERROR_BROKEN_PIPE
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.ERROR_NO_DATA
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.ERROR_PIPE_NOT_CONNECTED
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.WinApi

internal class WindowsPacketPipeNativeSession(
    private val api: WinApi,
    private val expected: WindowsPipeCaller,
    private val pipe: Pointer,
) : WindowsPacketPipeSession {
    private var aborted = false
    private var closed = false
    private val io = WindowsOverlappedPacketIo(pipe, api.nativeCalls)
    private val input = DataInputStream(io.input)
    private val output = DataOutputStream(io.output)

    override val channel = object : WindowsPacketChannel {
        override val input = this@WindowsPacketPipeNativeSession.input
        override val output = this@WindowsPacketPipeNativeSession.output
        override fun close() = abort()
    }

    override fun accept(cancelled: () -> Boolean): Boolean {
        if (cancelled() || api.stopRequested.get()) return false
        return io.connect()
    }

    override fun readLeaseId(cancelled: () -> Boolean): java.util.UUID? {
        val started = System.nanoTime()
        val bytes = ByteArray(16)
        var received = 0
        while (!cancelled() && !api.stopRequested.get()) {
            val remaining = java.util.concurrent.TimeUnit.SECONDS.toNanos(5) - (System.nanoTime() - started)
            if (remaining <= 0) return null
            val timeout = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)
            val count = try {
                io.read(bytes, received, bytes.size - received, timeout)
            } catch (_: java.net.SocketTimeoutException) {
                return null
            }
            if (count < 0) return null
            received += count
            if (received == bytes.size) {
                val buffer = java.nio.ByteBuffer.wrap(bytes)
                return java.util.UUID(buffer.long, buffer.long)
            }
        }
        return null
    }

    override fun authenticate(): WindowsPipeCaller {
        val pid = api.namedPipeClientProcessId(pipe)
        require(pid == expected.processId) { "Packet pipe process does not own the control lease" }
        return api.authenticateCaller(pipe, expected, pid)
    }

    @Synchronized
    override fun abort() {
        if (aborted || closed) return
        io.cancel()
        val disconnected = api.nativeCalls.kernelInt("DisconnectNamedPipe", arrayOf(pipe)) != 0
        val disconnectError = if (disconnected) 0 else api.nativeCalls.lastError()
        val alreadyDisconnected = disconnectError in setOf(
            ERROR_PIPE_NOT_CONNECTED, ERROR_NO_DATA, ERROR_BROKEN_PIPE,
        )
        check(disconnected || alreadyDisconnected) {
            "Could not disconnect packet pipe"
        }
        aborted = true
    }

    @Synchronized
    override fun close() {
        if (closed) return
        abort()
        io.close()
        check(api.nativeCalls.kernelInt("CloseHandle", arrayOf(pipe)) != 0) { "Could not close packet pipe" }
        closed = true
    }
}
