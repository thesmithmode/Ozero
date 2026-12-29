package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer

internal object WindowsPipeReadResult {
    private const val ERROR_BROKEN_PIPE = 109
    private const val ERROR_NO_DATA = 232

    fun byteCount(readSucceeded: Boolean, bytesRead: Int, errorCode: Int): Int {
        if (readSucceeded) return bytesRead
        if (errorCode == ERROR_BROKEN_PIPE || errorCode == ERROR_NO_DATA) return 0
        throw IllegalStateException("Named-pipe read failed (Win32 error $errorCode)")
    }
}

internal object WindowsNetworkPipeCleanup {
    fun close(
        caller: WindowsPipeCaller?,
        releaseOwner: (WindowsPipeCaller) -> Unit,
        recordFailure: (String, Throwable) -> Unit,
        traceClosed: () -> Unit,
        disconnect: () -> Unit,
        closeHandle: () -> Unit,
        clearActivePipe: () -> Unit,
    ) {
        caller?.let { owner ->
            runCatching { releaseOwner(owner) }
                .onFailure { failure -> runCatching { recordFailure("DISCONNECT", failure) } }
        }
        runCatching(traceClosed)
        runCatching(disconnect)
            .onFailure { failure -> runCatching { recordFailure("PIPE_DISCONNECT", failure) } }
        runCatching(closeHandle)
            .onFailure { failure -> runCatching { recordFailure("PIPE_CLOSE", failure) } }
        clearActivePipe()
    }
}

internal class WindowsActivePipeGuard {
    private val lock = Any()

    @Volatile var current: Pointer? = null
        private set

    fun publish(pipe: Pointer) = synchronized(lock) { current = pipe }

    fun disconnectCurrent(disconnect: (Pointer) -> Unit) = synchronized(lock) {
        current?.let(disconnect)
    }

    fun close(pipe: Pointer, closeHandle: (Pointer) -> Unit) = synchronized(lock) {
        if (current == pipe) current = null
        closeHandle(pipe)
    }
}

internal class WindowsNetworkPipeInputStream(
    private val readPipe: (ByteArray, Int, Int) -> Int,
) : java.io.InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
        if (length == 0) return 0
        val count = readPipe(buffer, offset, length)
        check(count in 0..length) { "Named-pipe read returned an invalid byte count" }
        return if (count == 0) -1 else count
    }
}

internal class WindowsNetworkPipeOutputStream(
    private val writePipe: (ByteArray, Int, Int) -> Int,
) : java.io.OutputStream() {
    override fun write(value: Int) = write(byteArrayOf(value.toByte()))

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
        var written = 0
        while (written < length) {
            val chunk = minOf(length - written, 16 * 1024)
            val count = writePipe(buffer, offset + written, chunk)
            check(count > 0) { "Named-pipe write made no progress" }
            check(count <= chunk) { "Named-pipe write exceeded the requested chunk" }
            written += count
        }
    }
}

internal class WindowsServiceControlCallbacks(
    private val requestStop: () -> Unit,
    private val disconnectActivePipe: () -> Unit,
    private val reportStopPending: () -> Unit,
) {
    fun handle(control: Int): Int {
        if (control == 1 || control == 5) {
            requestStop()
            disconnectActivePipe()
            reportStopPending()
        }
        return 0
    }
}

internal object WindowsServiceHandlerRegistration {
    fun register(registerHandler: () -> Pointer?, onRegistered: (Pointer) -> Unit): Boolean {
        val handle = registerHandler()
        if (handle == null || Pointer.nativeValue(handle) == 0L) return false
        onRegistered(handle)
        return true
    }
}
