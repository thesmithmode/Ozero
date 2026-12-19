package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.PacketTunnelProvider
import ru.ozero.desktop.vpn.core.TunnelOptions
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

private const val TUNSETIFF = 0x400454CA

class LinuxTunDevice internal constructor(
    val interfaceName: String,
    private var descriptor: Int,
    private val nativeCalls: LinuxTunCalls,
) : PacketTunnelDevice {
    override val name: String get() = interfaceName
    private val lifecycleLock = ReentrantReadWriteLock()
    private val packetReadBuffer = ThreadLocal.withInitial { ByteArray(MAX_IP_PACKET_SIZE) }

    val isOpen: Boolean
        get() = lifecycleLock.read { descriptor >= 0 }

    /** Non-blocking packet read for the shared desktop API; null means the TUN queue is empty. */
    override fun readPacket(): ByteArray? {
        val packet = packetReadBuffer.get()
        val bytesRead = readPacket(packet)
        return if (bytesRead <= 0) null else packet.copyOf(bytesRead)
    }

    /** Write a complete IP packet through the TUN interface. */
    override fun writePacket(packet: ByteArray) {
        require(packet.isNotEmpty() && packet.size <= MAX_IP_PACKET_SIZE) {
            "Packet size is outside the supported IPv4/IPv6 packet range"
        }
        writePacket(packet, 0, packet.size)
    }

    fun readPacket(destination: ByteArray, offset: Int = 0, length: Int = destination.size - offset): Int =
        lifecycleLock.read {
            require(offset >= 0 && length > 0 && offset <= destination.size - length) {
                "Packet buffer range is invalid"
            }
            val fd = requireOpenDescriptor()
            val packet = if (offset == 0 && length == destination.size) destination else ByteArray(length)
            try {
                val bytesRead = nativeCalls.read(fd, packet, length)
                if (bytesRead > length) {
                    throw IOException("TUN read returned an invalid packet length")
                }
                if (packet !== destination && bytesRead > 0) {
                    System.arraycopy(packet, 0, destination, offset, bytesRead)
                }
                bytesRead
            } catch (failure: NativeCallFailure) {
                if (failure.errorCode == EAGAIN) 0 else throw ioFailure("read TUN packet", failure)
            }
        }

    fun writePacket(source: ByteArray, offset: Int = 0, length: Int = source.size - offset): Int =
        lifecycleLock.read {
            require(offset >= 0 && length > 0 && offset <= source.size - length) {
                "Packet buffer range is invalid"
            }
            val fd = requireOpenDescriptor()
            val packet = if (offset == 0 &&
                length == source.size
            ) {
                source
            } else {
                source.copyOfRange(offset, offset + length)
            }
            try {
                val bytesWritten = nativeCalls.write(fd, packet, length)
                if (bytesWritten != length) {
                    throw IOException("TUN write accepted only part of a packet")
                }
                bytesWritten
            } catch (failure: NativeCallFailure) {
                throw ioFailure("write TUN packet", failure)
            }
        }

    override fun close() {
        lifecycleLock.write {
            val fd = descriptor
            if (fd < 0) return
            descriptor = -1
            try {
                nativeCalls.close(fd)
            } catch (failure: NativeCallFailure) {
                throw ioFailure("close TUN device", failure)
            }
        }
    }

    private fun requireOpenDescriptor(): Int {
        val fd = descriptor
        check(fd >= 0) { "TUN device is closed" }
        return fd
    }

    companion object {
        private const val IFF_TUN = 0x0001
        private const val IFF_NO_PI = 0x1000
        private const val O_RDWR = 0x0002
        private const val O_NONBLOCK = 0x0800
        private const val O_CLOEXEC = 0x80000
        private const val IFNAMSIZ = 16
        private const val IFREQ_SIZE = 40
        private const val EAGAIN = 11
        private const val MAX_IP_PACKET_SIZE = 65_575

        fun open(interfaceName: String): LinuxTunDevice = open(interfaceName) { NativeCalls.load() }

        internal fun open(interfaceName: String, load: () -> LinuxTunOpener): LinuxTunDevice {
            check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                "Linux TUN is unavailable on this operating system"
            }
            require(interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}"))) {
                "Linux TUN interface name must be 1 to 15 ASCII characters"
            }
            val calls = load()
            val descriptor = try {
                calls.open("/dev/net/tun", O_RDWR or O_NONBLOCK or O_CLOEXEC)
            } catch (failure: NativeCallFailure) {
                throw ioFailure("open /dev/net/tun", failure)
            }
            try {
                val request = ByteBuffer.allocate(IFREQ_SIZE).order(ByteOrder.nativeOrder())
                val nameBytes = interfaceName.toByteArray(StandardCharsets.US_ASCII)
                request.put(nameBytes)
                request.position(IFNAMSIZ)
                request.putShort((IFF_TUN or IFF_NO_PI).toShort())
                val attachedName = try {
                    calls.attach(descriptor, request.array())
                } catch (failure: NativeCallFailure) {
                    throw ioFailure("attach Linux TUN interface", failure)
                }
                return LinuxTunDevice(attachedName, descriptor, calls)
            } catch (failure: Throwable) {
                try {
                    calls.close(descriptor)
                } catch (failure: Throwable) {
                    DesktopApplicationExceptionLogging.recordCaught("Linux TUN", "Close tunnel descriptor", failure)
                }
                throw failure
            }
        }

        private fun ioFailure(operation: String, failure: NativeCallFailure): IOException {
            val detail = when (failure.errorCode) {
                1, 13 -> "permission denied; grant access to /dev/net/tun and CAP_NET_ADMIN"
                2 -> "the Linux TUN device is unavailable"
                19 -> "the Linux TUN device is not supported by this kernel"
                else -> "native error ${failure.errorCode}"
            }
            return IOException("$operation failed: $detail", failure)
        }
    }
}

/**
 * Opens a Linux layer-3 TUN device. This provider does not apply addresses, MTU, routes, or DNS;
 * it rejects requested configuration it cannot honor rather than silently ignoring it.
 */
class LinuxTunProvider : PacketTunnelProvider {
    override fun open(options: TunnelOptions): PacketTunnelDevice {
        require(options.addresses.isEmpty()) {
            "LinuxTunProvider opens packet I/O only; interface addresses are not configured yet"
        }
        require(options.routes.isEmpty()) {
            "LinuxTunProvider opens packet I/O only; routes are not configured yet"
        }
        require(options.dnsServers.isEmpty()) {
            "LinuxTunProvider opens packet I/O only; DNS is not configured yet"
        }
        require(options.mtu == TunnelOptions.DEFAULT_MTU) {
            "LinuxTunProvider opens packet I/O only; custom MTU is not configured yet"
        }
        return LinuxTunDevice.open(options.name)
    }
}

internal interface LinuxTunCalls {
    fun read(descriptor: Int, packet: ByteArray, length: Int): Int
    fun write(descriptor: Int, packet: ByteArray, length: Int): Int
    fun close(descriptor: Int): Int
}

internal interface LinuxTunOpener : LinuxTunCalls {
    fun open(path: String, flags: Int): Int
    fun attach(descriptor: Int, request: ByteArray): String
}

private class NativeCalls private constructor(
    private val library: Any,
    private val getFunction: java.lang.reflect.Method,
    private val invokeInt: java.lang.reflect.Method,
    private val memoryConstructor: java.lang.reflect.Constructor<*>,
    private val memoryWrite: java.lang.reflect.Method,
    private val lastErrorEnabled: Int,
) : LinuxTunOpener {
    override fun open(path: String, flags: Int): Int = call("open", path, flags)

    override fun attach(descriptor: Int, request: ByteArray): String {
        val memory = memoryConstructor.newInstance(request.size.toLong())
        memoryWrite.invoke(memory, 0L, request, 0, request.size)
        call("ioctl", descriptor, TUNSETIFF, memory)
        val getByteArray = memory.javaClass.getMethod(
            "getByteArray",
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val writtenName = getByteArray.invoke(memory, 0L, 16) as ByteArray
        val end = writtenName.indexOf(0)
        return String(writtenName, 0, if (end < 0) writtenName.size else end, StandardCharsets.US_ASCII)
    }

    override fun read(descriptor: Int, packet: ByteArray, length: Int): Int =
        call("read", descriptor, packet, length.toLong())

    override fun write(descriptor: Int, packet: ByteArray, length: Int): Int =
        call("write", descriptor, packet, length.toLong())

    override fun close(descriptor: Int): Int = call("close", descriptor)

    private fun call(functionName: String, vararg arguments: Any): Int {
        return try {
            val function = getFunction.invoke(library, functionName, lastErrorEnabled)
            invokeInt.invoke(function, arguments as Any) as Int
        } catch (failure: InvocationTargetException) {
            val cause = failure.targetException
            val errorCode = try {
                cause.javaClass.getMethod("getErrorCode").invoke(cause) as Int
            } catch (errorLookupFailure: Throwable) {
                cause.addSuppressed(errorLookupFailure)
                -1
            }
            throw NativeCallFailure(functionName, errorCode, cause)
        } catch (failure: ReflectiveOperationException) {
            throw IllegalStateException("Could not call Linux system function $functionName", failure)
        }
    }

    companion object {
        fun load(): NativeCalls {
            try {
                val libraryClass = Class.forName("com.sun.jna.NativeLibrary")
                val functionClass = Class.forName("com.sun.jna.Function")
                val memoryClass = Class.forName("com.sun.jna.Memory")
                val library = libraryClass.getMethod("getInstance", String::class.java).invoke(null, "c")
                val getFunction = libraryClass.getMethod(
                    "getFunction",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                )
                val invokeInt = functionClass.getMethod("invokeInt", Array<Any>::class.java)
                val memoryConstructor = memoryClass.getConstructor(Long::class.javaPrimitiveType)
                val memoryWrite = memoryClass.getMethod(
                    "write",
                    Long::class.javaPrimitiveType,
                    ByteArray::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                val lastErrorEnabled = functionClass.getField("THROW_LAST_ERROR").getInt(null)
                return NativeCalls(library, getFunction, invokeInt, memoryConstructor, memoryWrite, lastErrorEnabled)
            } catch (failure: ReflectiveOperationException) {
                throw IllegalStateException(
                    "Linux TUN requires JNA on the desktop runtime classpath",
                    failure,
                )
            }
        }
    }
}

private class NativeCallFailure(
    val functionName: String,
    val errorCode: Int,
    cause: Throwable,
) : RuntimeException("Linux system call $functionName failed with errno $errorCode", cause)
