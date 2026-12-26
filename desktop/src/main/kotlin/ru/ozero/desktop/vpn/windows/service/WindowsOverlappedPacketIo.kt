package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

internal interface WindowsPacketDuplexIo : AutoCloseable {
    val input: InputStream
    val output: OutputStream
    fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Long): Int
    fun cancel()
}

/** Independent overlapped reads and writes on one packet-pipe handle. */
internal class WindowsOverlappedPacketIo(
    private val handle: Pointer,
    private val native: WindowsNetworkServiceNativeCalls,
    private val onPending: ((String) -> Unit)? = null,
) : WindowsPacketDuplexIo {
    private val gate = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private var cancelled = false
    private var released = false
    private val read = Operation()
    private val write = try {
        Operation()
    } catch (failure: Throwable) {
        try {
            read.close()
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
            throw WindowsPacketStartFailure(read, failure)
        }
        throw failure
    }

    override val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            this@WindowsOverlappedPacketIo.read(buffer, offset, length, INFINITE)
    }
    override val output: OutputStream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
            synchronized(writeLock) {
                var written = 0
                while (written < length) {
                    val size = minOf(length - written, BUFFER_BYTES)
                    write.buffer.write(0, buffer, offset + written, size)
                    val count = perform("WriteFile", write, size, INFINITE)
                    if (count <= 0) throw IOException("Packet pipe write made no progress")
                    written += count
                }
            }
        }
    }

    /** Only called before the packet pumps start; the server handle must be overlapped. */
    fun connect(): Boolean = synchronized(readLock) {
        val state = synchronized(gate) gate@{
            ensureOpen()
            prepare(read)
            val result = native.kernelInt("ConnectNamedPipe", arrayOf(handle, read.overlapped))
            if (result != 0) return@gate CONNECTED
            when (native.lastError()) {
                ERROR_PIPE_CONNECTED -> CONNECTED
                ERROR_IO_PENDING -> PENDING
                else -> FAILED
            }
        }
        when (state) {
            CONNECTED -> true
            PENDING -> complete(read, INFINITE, readOperation = true) >= 0
            else -> false
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Long): Int {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
        require(timeoutMillis in 0..INFINITE)
        if (length == 0) return 0
        return synchronized(readLock) {
            val count = perform("ReadFile", read, minOf(length, BUFFER_BYTES), timeoutMillis)
            if (count <= 0) return@synchronized -1
            read.buffer.read(0, buffer, offset, count)
            count
        }
    }

    private fun perform(name: String, operation: Operation, size: Int, timeoutMillis: Long): Int {
        val immediate = synchronized(gate) {
            ensureOpen()
            prepare(operation)
            val arguments = arrayOf(handle, operation.buffer, size, operation.count, operation.overlapped)
            val ok = native.kernelInt(name, arguments)
            if (ok != 0) {
                true
            } else {
                val error = native.lastError()
                if (error != ERROR_IO_PENDING) return errorResult(name == "ReadFile", error)
                false
            }
        }
        val count = if (immediate) {
            result(operation, wait = false, readOperation = name == "ReadFile")
        } else {
            onPending?.let { runCatching { it(name) } }
            complete(operation, timeoutMillis, readOperation = name == "ReadFile")
        }
        if (count < -1 || count > size) throw IOException("Packet pipe returned an invalid byte count")
        return count
    }

    private fun prepare(operation: Operation) {
        operation.overlapped.clear()
        operation.overlapped.setPointer(EVENT_OFFSET, operation.event)
        operation.count.clear()
        check(native.kernelInt("ResetEvent", arrayOf(operation.event)) != 0) { "Could not reset packet I/O event" }
    }

    private fun complete(operation: Operation, timeoutMillis: Long, readOperation: Boolean): Int {
        val timeout = if (timeoutMillis == INFINITE) -1 else timeoutMillis.toInt()
        return when (native.kernelInt("WaitForSingleObject", arrayOf(operation.event, timeout))) {
            WAIT_OBJECT_0 -> result(operation, wait = false, readOperation)
            WAIT_TIMEOUT -> {
                cancelAndDrain(operation)
                throw SocketTimeoutException("Windows packet pipe operation timed out")
            }
            else -> {
                cancelAndDrain(operation)
                throw IOException("Could not wait for Windows packet pipe operation")
            }
        }
    }

    private fun cancelAndDrain(operation: Operation) {
        val cancelFailure = runCatching {
            synchronized(gate) {
                val ok = native.kernelInt("CancelIoEx", arrayOf(handle, operation.overlapped)) != 0
                val error = if (ok) 0 else native.lastError()
                check(ok || error == ERROR_NOT_FOUND) { "Could not cancel Windows packet operation" }
            }
        }.exceptionOrNull()
        // A cancellation request does not itself mean that OVERLAPPED and its buffer are free to reuse.
        native.kernelInt("GetOverlappedResult", arrayOf(handle, operation.overlapped, operation.count, 1))
        cancelFailure?.let { throw it }
    }

    private fun result(operation: Operation, wait: Boolean, readOperation: Boolean): Int {
        val ok = native.kernelInt(
            "GetOverlappedResult", arrayOf(handle, operation.overlapped, operation.count, if (wait) 1 else 0),
        )
        if (ok != 0) return operation.count.getInt(0)
        return errorResult(readOperation, native.lastError())
    }

    private fun errorResult(readOperation: Boolean, error: Int): Int {
        if (readOperation && error in DISCONNECT_ERRORS) return -1
        throw IOException("Windows packet pipe I/O failed (Win32 error $error)")
    }

    override fun cancel() = synchronized(gate) {
        cancelled = true
        val ok = native.kernelInt("CancelIoEx", arrayOf(handle, Pointer.NULL)) != 0
        val error = if (ok) 0 else native.lastError()
        check(ok || error == ERROR_NOT_FOUND) { "Could not cancel Windows packet pipe I/O" }
    }

    override fun close() {
        synchronized(readLock) {
            synchronized(writeLock) {
                releaseOperations()
            }
        }
    }

    private fun releaseOperations() = synchronized(gate) {
        check(cancelled) { "Cancel packet pipe I/O before releasing its events" }
        if (!released) {
            read.close()
            write.close()
            released = true
        }
    }

    private fun ensureOpen() = check(!cancelled && !released) { "Windows packet pipe is closing" }

    private inner class Operation : AutoCloseable {
        val overlapped = Memory(OVERLAPPED_BYTES)
        val count = Memory(4)
        val buffer = Memory(BUFFER_BYTES.toLong())
        val event: Pointer = native.kernelPointer("CreateEventW", arrayOf(Pointer.NULL, 1, 0, Pointer.NULL))
            ?.takeIf { Pointer.nativeValue(it) != 0L && Pointer.nativeValue(it) != -1L }
            ?: throw IOException("Could not create Windows packet I/O event")
        private var eventClosed = false

        override fun close() {
            if (eventClosed) return
            check(native.kernelInt("CloseHandle", arrayOf(event)) != 0) { "Could not close packet I/O event" }
            eventClosed = true
            overlapped.close()
            count.close()
            buffer.close()
        }
    }

    private companion object {
        const val BUFFER_BYTES = 65_536
        const val WAIT_OBJECT_0 = 0
        const val WAIT_TIMEOUT = 258
        const val ERROR_IO_PENDING = 997
        const val ERROR_PIPE_CONNECTED = 535
        const val ERROR_NOT_FOUND = 1168
        const val CONNECTED = 1
        const val PENDING = 2
        const val FAILED = 3
        val DISCONNECT_ERRORS = setOf(109, 232, 233, 995)
        val EVENT_OFFSET = if (Native.POINTER_SIZE == 8) 24L else 16L
        val OVERLAPPED_BYTES = EVENT_OFFSET + Native.POINTER_SIZE
        const val INFINITE = 0xffff_ffffL
    }
}
