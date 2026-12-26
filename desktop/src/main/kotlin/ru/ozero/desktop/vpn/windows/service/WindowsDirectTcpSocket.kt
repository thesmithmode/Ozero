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

/** Service-owned IPv4 TCP/443 socket. It is not exposed as a general broker operation. */
internal class WindowsDirectTcpSocket private constructor(
    private val api: WindowsDirectWinsock,
    private val handle: Pointer,
    override val flow: WindowsEgressGuard.UnderlayFlow,
) : WindowsDirectBoundSocket {
    private val lifecycle = ReentrantLock()
    private val idle = lifecycle.newCondition()
    private val closeLock = Any()
    private var stopping = false
    private var shutdownComplete = false
    private var activeOperations = 0
    private var socketClosed = false
    private var winsockClosed = false

    override fun connect() {
        lifecycle.withLock {
            check(!stopping && !socketClosed) { "Direct socket is stopping" }
            activeOperations++
        }
        try {
            val destination = sockaddr(flow.remoteAddress, flow.remotePort)
            val result = api.connect(handle, destination, SOCKADDR_V4_BYTES)
            if (result != 0) {
                val error = api.WSAGetLastError()
                if (error != WSAEWOULDBLOCK) throw IOException("Direct TCP connect failed ($error)")
                awaitConnection()
            }
        } finally {
            lifecycle.withLock {
                activeOperations--
                idle.signalAll()
            }
        }
    }

    private fun awaitConnection() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CONNECT_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            lifecycle.withLock { check(!stopping) { "Direct TCP connect was cancelled" } }
            val writeSet = Memory(FD_SET_BYTES.toLong()).apply {
                clear()
                setInt(0, 1)
                setPointer(FD_SET_POINTER_OFFSET.toLong(), handle)
            }
            val errorSet = Memory(FD_SET_BYTES.toLong()).apply {
                clear()
                setInt(0, 1)
                setPointer(FD_SET_POINTER_OFFSET.toLong(), handle)
            }
            val timeout = Memory(8).apply { setInt(0, 0); setInt(4, SELECT_TIMEOUT_MICROS) }
            val result = api.select(0, null, writeSet, errorSet, timeout)
            if (result < 0) throw IOException("Direct TCP connection wait failed (${api.WSAGetLastError()})")
            if (result == 0) continue
            val error = readOption(api, handle, SOL_SOCKET, SO_ERROR)
            if (error != 0) throw IOException("Direct TCP connect failed ($error)")
            return
        }
        throw IOException("Direct TCP connect timed out")
    }

    override fun shutdown() = synchronized(closeLock) {
        val needsShutdown = lifecycle.withLock {
            if (socketClosed) return@synchronized
            stopping = true
            !shutdownComplete
        }
        if (needsShutdown && api.shutdown(handle, SHUTDOWN_BOTH) != 0) {
            val error = api.WSAGetLastError()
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
                if (api.closesocket(handle) != 0) throw IOException("Direct socket close failed (${api.WSAGetLastError()})")
                socketClosed = true
            }
            if (!winsockClosed) {
                if (api.WSACleanup() != 0) throw IOException("Winsock cleanup failed (${api.WSAGetLastError()})")
                winsockClosed = true
            }
        }
    }

    companion object {
        /** Opens only on the guard's current verified physical IPv4 interface. */
        fun open(destination: String): WindowsDirectTcpSocket {
            check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
            val remote = RouteInputs.ip(destination)
            require(remote.family == 4 && remote.literal == destination) { "Direct endpoint must be a numeric IPv4 address" }
            val index = WindowsEgressGuard.underlayInterfaceIndex()
            val adapter = NetworkInterface.getByIndex(index) ?: throw IOException("Direct physical adapter is unavailable")
            val source = adapter.inetAddresses.asSequence().filterIsInstance<Inet4Address>().firstOrNull {
                !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress
            } ?: throw IOException("Direct physical adapter has no usable IPv4 address")
            return openBound(loadWinsock(), index, source.hostAddress, destination) { it.validatePhysicalInterface() }
        }

        internal fun openBound(
            api: WindowsDirectWinsock,
            interfaceIndex: Int,
            source: String,
            destination: String,
            validate: (WindowsEgressGuard.UnderlayFlow) -> Unit,
        ): WindowsDirectTcpSocket {
            require(interfaceIndex in 1..0x00ff_ffff) { "Direct interface index is invalid" }
            val localIp = RouteInputs.ip(source)
            val remoteIp = RouteInputs.ip(destination)
            require(localIp.family == 4 && localIp.literal == source && remoteIp.family == 4 && remoteIp.literal == destination) {
                "Direct socket addresses must be canonical IPv4 literals"
            }
            WindowsEgressGuard.UnderlayFlow(interfaceIndex, source, 1, destination, 443).validate(0)
            val startup = Memory(512)
            val startupStatus = api.WSAStartup(0x0202, startup)
            if (startupStatus != 0) throw IOException("Winsock startup failed ($startupStatus)")
            var handle: Pointer? = null
            try {
                handle = api.socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
                if (handle == null || Pointer.nativeValue(handle) == -1L) {
                    throw IOException("Direct socket creation failed (${api.WSAGetLastError()})")
                }
                setOption(api, handle, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, 1)
                setOption(api, handle, IPPROTO_IP, IP_UNICAST_IF, Integer.reverseBytes(interfaceIndex))
                val nonblocking = IntByReference(1)
                if (api.ioctlsocket(handle, FIONBIO, nonblocking) != 0) {
                    throw IOException("Direct socket nonblocking setup failed (${api.WSAGetLastError()})")
                }
                if (api.bind(handle, sockaddr(source, 0), SOCKADDR_V4_BYTES) != 0) {
                    throw IOException("Direct socket bind failed (${api.WSAGetLastError()})")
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
                val flow = WindowsEgressGuard.UnderlayFlow(interfaceIndex, source, port, destination, 443)
                flow.validate(0)
                validate(flow)
                return WindowsDirectTcpSocket(api, handle, flow)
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
                throw IOException("Direct socket option failed (${api.WSAGetLastError()})")
            }
        }
        private fun readOption(api: WindowsDirectWinsock, socket: Pointer, level: Int, option: Int): Int {
            val data = Memory(4)
            val size = IntByReference(4)
            if (api.getsockopt(socket, level, option, data, size) != 0 || size.value != 4) {
                throw IOException("Direct socket option query failed (${api.WSAGetLastError()})")
            }
            return data.getInt(0)
        }
        private const val AF_INET = 2
        private const val SOCK_STREAM = 1
        private const val IPPROTO_IP = 0
        private const val IPPROTO_TCP = 6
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
            if (api.closesocket(socket) != 0) throw IOException("Direct socket cleanup failed (${api.WSAGetLastError()})")
            handle = null
        }
        if (!winsockClosed) {
            if (api.WSACleanup() != 0) throw IOException("Winsock cleanup failed (${api.WSAGetLastError()})")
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
    fun shutdown(socket: Pointer, how: Int): Int
    fun closesocket(socket: Pointer): Int
}
