package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

internal enum class WindowsDirectTransport(val socketType: Int, val protocol: Int) {
    TCP(1, 6),
    UDP(2, 17),
}

/** Service-owned IPv4 socket. It is not exposed as a general broker operation. */
internal class WindowsDirectSocket private constructor(
    private val api: WindowsDirectWinsock,
    private val handle: Pointer,
    override val flow: WindowsEgressGuard.DirectFlow,
) : WindowsDirectBoundSocket {
    private val lifecycle = ReentrantLock()
    private val idle = lifecycle.newCondition()
    private val closeLock = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private val readBuffer = Memory(MAX_DATAGRAM_BYTES.toLong())
    private val writeBuffer = Memory(MAX_DATAGRAM_BYTES.toLong())
    private val readWait = WaitBuffers()
    private val writeWait = WaitBuffers()
    private var stopping = false
    private var shutdownComplete = false
    private var connected = false
    private var activeOperations = 0
    private var socketClosed = false
    private var winsockClosed = false

    override fun connect() = synchronized(writeLock) {
        lifecycle.withLock {
            check(!stopping && !socketClosed && !connected) { "Direct socket cannot connect" }
            activeOperations++
        }
        try {
            val destination = sockaddr(flow.remoteAddress, flow.remotePort)
            val result = api.connect(handle, destination, SOCKADDR_V4_BYTES)
            if (result != 0) {
                val error = Native.getLastError()
                if (error != WSAEWOULDBLOCK) throw IOException("Direct TCP connect failed ($error)")
                awaitConnection()
            }
            lifecycle.withLock {
                check(!stopping) { "Direct TCP connect was cancelled" }
                connected = true
            }
        } finally {
            lifecycle.withLock {
                activeOperations--
                idle.signalAll()
            }
        }
    }

    /** Each direction has one caller and one reusable native buffer; shutdown interrupts both. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        require(flow.protocol == IPPROTO_TCP) { "Direct socket is not a TCP stream" }
        return readInternal(buffer, offset, length, datagram = false)
    }

    fun receiveDatagram(buffer: ByteArray): Int {
        require(flow.protocol == IPPROTO_UDP && buffer.size >= MAX_DATAGRAM_BYTES)
        return readInternal(buffer, 0, buffer.size, datagram = true)
    }

    private fun readInternal(buffer: ByteArray, offset: Int, length: Int, datagram: Boolean): Int = synchronized(readLock) {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
        if (length == 0) return@synchronized 0
        beginConnectedOperation()
        try {
            var result = 0
            var complete = false
            val limit = minOf(length, if (datagram) MAX_DATAGRAM_BYTES else IO_BUFFER_BYTES)
            while (!complete) {
                ensureRunning()
                val count = api.recv(handle, readBuffer, limit, 0)
                if (count > 0) {
                    if (count > limit) throw IOException("Direct socket receive exceeded buffer")
                    readBuffer.read(0, buffer, offset, count)
                    result = count
                    complete = true
                } else if (count == 0) {
                    result = if (datagram) 0 else -1
                    complete = true
                } else {
                    if (Native.getLastError() != WSAEWOULDBLOCK) throw IOException("Direct TCP receive failed")
                    waitReady(readWait, read = true)
                }
            }
            result
        } finally {
            endOperation()
        }
    }

    fun write(buffer: ByteArray, offset: Int, length: Int) {
        require(flow.protocol == IPPROTO_TCP) { "Direct socket is not a TCP stream" }
        writeInternal(buffer, offset, length, datagram = false)
    }

    fun sendDatagram(buffer: ByteArray) {
        require(flow.protocol == IPPROTO_UDP && buffer.size <= MAX_DATAGRAM_BYTES)
        writeInternal(buffer, 0, buffer.size, datagram = true)
    }

    private fun writeInternal(buffer: ByteArray, offset: Int, length: Int, datagram: Boolean) = synchronized(writeLock) {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
        if (length == 0 && !datagram) return@synchronized
        beginConnectedOperation()
        try {
            var written = 0
            var complete = false
            while (!complete) {
                ensureRunning()
                val size = minOf(length - written, if (datagram) MAX_DATAGRAM_BYTES else IO_BUFFER_BYTES)
                if (size > 0) writeBuffer.write(0, buffer, offset + written, size)
                val count = api.send(handle, writeBuffer, size, 0)
                if (count > 0 || (datagram && count == 0 && size == 0)) {
                    if (count > size) throw IOException("Direct TCP send exceeded buffer")
                    if (datagram && count != size) throw IOException("Direct UDP datagram was partially sent")
                    written += count
                    complete = written == length
                } else {
                    if (count == 0 || Native.getLastError() != WSAEWOULDBLOCK) {
                        throw IOException("Direct TCP send failed")
                    }
                    waitReady(writeWait, read = false)
                }
            }
        } finally {
            endOperation()
        }
    }

    private fun beginConnectedOperation() = lifecycle.withLock {
        check(connected && !stopping && !socketClosed) { "Direct socket is not active" }
        activeOperations++
    }

    private fun endOperation() = lifecycle.withLock {
        activeOperations--
        idle.signalAll()
    }

    private fun ensureRunning() = lifecycle.withLock {
        check(!stopping && !socketClosed) { "Direct socket is stopping" }
    }

    private fun waitReady(buffers: WaitBuffers, read: Boolean): Boolean {
        buffers.prepare(handle)
        val ready = if (read) buffers.ready else null
        val writable = if (read) null else buffers.ready
        val result = api.select(0, ready, writable, buffers.errors, buffers.timeout)
        if (result < 0) throw IOException("Direct socket readiness wait failed")
        if (result > 0 && buffers.errors.getInt(0) != 0) throw IOException("Direct socket reported an error")
        return result > 0
    }

    private fun awaitConnection() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CONNECT_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            lifecycle.withLock { check(!stopping) { "Direct TCP connect was cancelled" } }
            if (!waitReady(writeWait, read = false)) continue
            val error = readOption(api, handle, SOL_SOCKET, SO_ERROR)
            if (error != 0) throw IOException("Direct TCP connect failed ($error)")
            return
        }
        throw IOException("Direct TCP connect timed out")
    }

    private class WaitBuffers {
        val ready = Memory(FD_SET_BYTES.toLong())
        val errors = Memory(FD_SET_BYTES.toLong())
        val timeout = Memory(8)

        fun prepare(socket: Pointer) {
            prepareSet(ready, socket)
            prepareSet(errors, socket)
            timeout.setInt(0, 0)
            timeout.setInt(4, SELECT_TIMEOUT_MICROS)
        }

        private fun prepareSet(set: Memory, socket: Pointer) {
            set.clear()
            set.setInt(0, 1)
            set.setPointer(FD_SET_POINTER_OFFSET.toLong(), socket)
        }
    }

    override fun shutdown() = synchronized(closeLock) {
        val needsShutdown = lifecycle.withLock {
            if (socketClosed) return@synchronized
            stopping = true
            !shutdownComplete
        }
        if (needsShutdown && api.shutdown(handle, SHUTDOWN_BOTH) != 0) {
            val error = Native.getLastError()
            // An unconnected socket has no active stream to interrupt.
            if (error != WSAENOTCONN) throw IOException("Direct socket shutdown failed ($error)")
        }
        lifecycle.withLock { shutdownComplete = true }
    }

    override fun close() = synchronized(closeLock) {
        shutdown()
        lifecycle.withLock {
            var remaining = TimeUnit.SECONDS.toNanos(CLOSE_TIMEOUT_SECONDS)
            while (activeOperations != 0 && remaining > 0) remaining = idle.awaitNanos(remaining)
            check(activeOperations == 0) { "Direct socket operations did not stop" }
            if (!socketClosed) {
                if (api.closesocket(handle) != 0) throw IOException("Direct socket close failed (${Native.getLastError()})")
                socketClosed = true
            }
            if (!winsockClosed) {
                if (api.WSACleanup() != 0) throw IOException("Winsock cleanup failed (${Native.getLastError()})")
                winsockClosed = true
            }
        }
    }

    companion object {
        /** Opens only on the guard's current verified physical IPv4 interface. */
        fun open(
            destination: String,
            remotePort: Int,
            transport: WindowsDirectTransport = WindowsDirectTransport.TCP,
        ): WindowsDirectSocket {
            check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
            val remote = RouteInputs.ip(destination)
            require(remote.family == 4 && remote.literal == destination) { "Direct endpoint must be a numeric IPv4 address" }
            val index = WindowsEgressGuard.underlayInterfaceIndex()
            val adapter = NetworkInterface.getByIndex(index) ?: throw IOException("Direct physical adapter is unavailable")
            val source = adapter.inetAddresses.asSequence().filterIsInstance<Inet4Address>().firstOrNull {
                !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress
            } ?: throw IOException("Direct physical adapter has no usable IPv4 address")
            return openBound(loadWinsock(), index, source.hostAddress, destination, remotePort, transport) {
                it.validatePhysicalInterface()
            }
        }

        internal fun openBound(
            api: WindowsDirectWinsock,
            interfaceIndex: Int,
            source: String,
            destination: String,
            remotePort: Int,
            transport: WindowsDirectTransport = WindowsDirectTransport.TCP,
            validate: (WindowsEgressGuard.DirectFlow) -> Unit,
        ): WindowsDirectSocket {
            require(interfaceIndex in 1..0x00ff_ffff) { "Direct interface index is invalid" }
            val localIp = RouteInputs.ip(source)
            val remoteIp = RouteInputs.ip(destination)
            require(localIp.family == 4 && localIp.literal == source && remoteIp.family == 4 && remoteIp.literal == destination) {
                "Direct socket addresses must be canonical IPv4 literals"
            }
            WindowsEgressGuard.DirectFlow(interfaceIndex, source, 1, destination, remotePort, transport.protocol).validate(0)
            val startup = Memory(512)
            val startupStatus = api.WSAStartup(0x0202, startup)
            if (startupStatus != 0) throw IOException("Winsock startup failed ($startupStatus)")
            var handle: Pointer? = null
            try {
                handle = api.socket(AF_INET, transport.socketType, transport.protocol)
                if (handle == null || Pointer.nativeValue(handle) == -1L) {
                    throw IOException("Direct socket creation failed (${Native.getLastError()})")
                }
                setOption(api, handle, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, 1)
                setOption(api, handle, IPPROTO_IP, IP_UNICAST_IF, Integer.reverseBytes(interfaceIndex))
                val nonblocking = IntByReference(1)
                if (api.ioctlsocket(handle, FIONBIO, nonblocking) != 0) {
                    throw IOException("Direct socket nonblocking setup failed (${Native.getLastError()})")
                }
                if (api.bind(handle, sockaddr(source, 0), SOCKADDR_V4_BYTES) != 0) {
                    throw IOException("Direct socket bind failed (${Native.getLastError()})")
                }
                if (readOption(api, handle, IPPROTO_IP, IP_UNICAST_IF) != interfaceIndex ||
                    readOption(api, handle, SOL_SOCKET, SO_EXCLUSIVEADDRUSE) == 0
                ) {
                    throw IOException("Direct socket binding could not be verified")
                }
                val local = Memory(SOCKADDR_V4_BYTES.toLong())
                val size = IntByReference(SOCKADDR_V4_BYTES)
                if (api.getsockname(handle, local, size) != 0 || size.value != SOCKADDR_V4_BYTES ||
                    local.getShort(0).toInt() != AF_INET ||
                    !local.getByteArray(4, 4).contentEquals(InetAddress.getByName(source).address)
                ) {
                    throw IOException("Direct socket source could not be verified")
                }
                val port = java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(local.getShort(2)))
                val flow = WindowsEgressGuard.DirectFlow(
                    interfaceIndex, source, port, destination, remotePort, transport.protocol,
                )
                flow.validate(0)
                validate(flow)
                return WindowsDirectSocket(api, handle, flow)
            } catch (failure: Throwable) {
                val retained = WindowsDirectSocketStartupCleanup(api, handle?.takeUnless { Pointer.nativeValue(it) == -1L })
                try {
                    retained.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    throw WindowsDirectFlowStartFailure(retained, failure)
                }
                throw failure
            }
        }

        private fun loadWinsock(): WindowsDirectWinsock = Native.load("Ws2_32", WindowsDirectWinsock::class.java)
        private fun sockaddr(address: String, port: Int): Memory {
            val bytes = InetAddress.getByName(address).address
            require(bytes.size == 4 && port in 0..65_535)
            return Memory(SOCKADDR_V4_BYTES.toLong()).apply {
                clear()
                setShort(0, AF_INET.toShort())
                setShort(2, java.lang.Short.reverseBytes(port.toShort()))
                write(4, bytes, 0, 4)
            }
        }
        private fun setOption(api: WindowsDirectWinsock, socket: Pointer, level: Int, option: Int, value: Int) {
            val data = Memory(4).apply { setInt(0, value) }
            if (api.setsockopt(socket, level, option, data, 4) != 0) {
                throw IOException("Direct socket option failed (${Native.getLastError()})")
            }
        }
        private fun readOption(api: WindowsDirectWinsock, socket: Pointer, level: Int, option: Int): Int {
            val data = Memory(4)
            val size = IntByReference(4)
            if (api.getsockopt(socket, level, option, data, size) != 0 || size.value != 4) {
                throw IOException("Direct socket option query failed (${Native.getLastError()})")
            }
            return data.getInt(0)
        }
        private const val AF_INET = 2
        private const val IPPROTO_IP = 0
        private const val IPPROTO_TCP = 6
        private const val IPPROTO_UDP = 17
        private const val SOL_SOCKET = 0xffff
        private const val SO_EXCLUSIVEADDRUSE = -5
        private const val SO_ERROR = 0x1007
        private const val IP_UNICAST_IF = 31
        private const val FIONBIO = -2147195266 // 0x8004667e
        private const val SHUTDOWN_BOTH = 2
        private const val WSAEWOULDBLOCK = 10035
        private const val WSAENOTCONN = 10057
        private const val SOCKADDR_V4_BYTES = 16
        private const val FD_SET_POINTER_OFFSET = 8
        private const val FD_SET_BYTES = 16
        private const val IO_BUFFER_BYTES = 16 * 1024
        private const val MAX_DATAGRAM_BYTES = 65_507
        private const val SELECT_TIMEOUT_MICROS = 250_000
        private const val CONNECT_TIMEOUT_SECONDS = 5L
        private const val CLOSE_TIMEOUT_SECONDS = 5L
    }
}

private class WindowsDirectSocketStartupCleanup(
    private val api: WindowsDirectWinsock,
    private var handle: Pointer?,
) : AutoCloseable {
    private var winsockClosed = false

    @Synchronized
    override fun close() {
        handle?.let { socket ->
            if (api.closesocket(socket) != 0) throw IOException("Direct socket cleanup failed (${Native.getLastError()})")
            handle = null
        }
        if (!winsockClosed) {
            if (api.WSACleanup() != 0) throw IOException("Winsock cleanup failed (${Native.getLastError()})")
            winsockClosed = true
        }
    }
}

/** Winsock uses pointer-sized SOCKET values on the only supported Windows target (x64). */
internal interface WindowsDirectWinsock : WindowsDirectWinsockSetup, WindowsDirectWinsockIo

internal interface WindowsDirectWinsockSetup : StdCallLibrary {
    fun WSAStartup(version: Int, data: Pointer): Int
    fun WSACleanup(): Int
    fun WSAGetLastError(): Int
    fun socket(family: Int, type: Int, protocol: Int): Pointer?
    fun setsockopt(socket: Pointer, level: Int, option: Int, value: Pointer, length: Int): Int
    fun getsockopt(socket: Pointer, level: Int, option: Int, value: Pointer, length: IntByReference): Int
    fun ioctlsocket(socket: Pointer, command: Int, value: IntByReference): Int
    fun bind(socket: Pointer, address: Pointer, length: Int): Int
    fun getsockname(socket: Pointer, address: Pointer, length: IntByReference): Int
}

internal interface WindowsDirectWinsockIo : StdCallLibrary {
    fun connect(socket: Pointer, address: Pointer, length: Int): Int
    fun select(count: Int, read: Pointer?, write: Pointer?, except: Pointer?, timeout: Pointer): Int
    fun recv(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int
    fun send(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int
    fun shutdown(socket: Pointer, how: Int): Int
    fun closesocket(socket: Pointer): Int
}
