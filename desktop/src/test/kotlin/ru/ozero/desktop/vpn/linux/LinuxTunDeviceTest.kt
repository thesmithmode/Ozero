package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.lang.reflect.Constructor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.TunnelOptions

class LinuxTunDeviceTest {
    @Test
    fun `attachment sends native ifreq and uses the returned name and descriptor until close`() = withOsName("Linux") {
        val calls = FakeLinuxTunCalls()
        val opener = object : LinuxTunOpener, LinuxTunCalls by calls {
            override fun open(path: String, flags: Int): Int {
                assertEquals("/dev/net/tun", path)
                assertEquals(0x80802, flags)
                return 45
            }

            override fun attach(descriptor: Int, request: ByteArray): String {
                assertEquals(45, descriptor)
                val expected = ByteBuffer.allocate(40).order(ByteOrder.nativeOrder())
                expected.put("ozero-123456789".toByteArray())
                expected.putShort(16, 0x1001)
                assertArrayEquals(expected.array(), request)
                return "tun42"
            }
        }
        LinuxTunDevice.open("ozero-123456789") { opener }.use { device ->
            assertEquals("tun42", device.name)
            val buffer = ByteArray(6) { 9 }
            assertEquals(4, device.readPacket(buffer, length = 4))
            assertArrayEquals(byteArrayOf(1, 2, 3, 4, 9, 9), buffer)
            assertEquals(4, device.writePacket(buffer, length = 4))
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), calls.writeBuffers.single())
            assertEquals(5, device.writePacket(buffer, offset = 1))
            assertArrayEquals(byteArrayOf(2, 3, 4, 9, 9), calls.writeBuffers.last())
            assertTrue(calls.closedDescriptors.isEmpty())
        }
        assertEquals(listOf(45), calls.closedDescriptors)
    }

    @Test
    fun `attachment failure releases only acquired descriptors and preserves original error`() = withOsName("Linux") {
        for (stage in listOf("open", "attach", "close")) {
            val calls = FakeLinuxTunCalls(closeFailure = if (stage == "close") nativeFailure(9) else null)
            val failure = nativeFailure(if (stage == "open") 2 else 13)
            val opener = object : LinuxTunOpener, LinuxTunCalls by calls {
                override fun open(path: String, flags: Int): Int = if (stage == "open") throw failure else 45
                override fun attach(descriptor: Int, request: ByteArray): String = throw failure
            }
            val error = assertThrows(IOException::class.java) { LinuxTunDevice.open("tun0") { opener } }
            assertSame(failure, error.cause)
            assertTrue(error.message.orEmpty().startsWith(if (stage == "open") "open /dev/net/tun" else "attach Linux"))
            assertEquals(if (stage == "open") emptyList() else listOf(45), calls.closedDescriptors)
        }
    }

    @Test
    fun `packet reads reuse the staging buffer and return stable packet arrays`() {
        val calls = FakeLinuxTunCalls()
        val device = LinuxTunDevice("ozero-test", 4, calls)

        val firstPacket = requireNotNull(device.readPacket())
        val secondPacket = requireNotNull(device.readPacket())

        assertSame(calls.readBuffers[0], calls.readBuffers[1])
        assertNotSame(firstPacket, secondPacket)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), firstPacket)
        assertArrayEquals(byteArrayOf(2, 3, 4, 5), secondPacket)
    }

    @Test
    fun `nonblocking reads return null when no packet is queued`() {
        val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(readResult = 0))

        assertNull(device.readPacket())
        assertTrue(device.isOpen)
    }

    @Test
    fun `negative native read results are treated as an empty queue`() {
        val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(readResult = -1))

        assertNull(device.readPacket())
    }

    @Test
    fun `empty native reads never copy a staged packet into a slice`() {
        for (result in listOf(-1, 0)) {
            val calls = FakeLinuxTunCalls(readResult = result)
            LinuxTunDevice("ozero-test", 4, calls).use { device ->
                val destination = ByteArray(5) { 42 }
                assertEquals(result, device.readPacket(destination, offset = 1, length = 3))
                assertArrayEquals(ByteArray(5) { 42 }, destination)
                assertEquals(listOf(3), calls.readLengths)
            }
        }
    }

    @Test
    fun `overflowing buffer ranges fail validation before allocating or calling native code`() {
        val calls = FakeLinuxTunCalls()
        LinuxTunDevice("ozero-test", 4, calls).use { device ->
            val packet = byteArrayOf(1, 2)
            val read = assertThrows(IllegalArgumentException::class.java) {
                device.readPacket(packet, offset = Int.MAX_VALUE, length = 1)
            }
            val write = assertThrows(IllegalArgumentException::class.java) {
                device.writePacket(packet, offset = Int.MAX_VALUE, length = 1)
            }
            assertEquals("Packet buffer range is invalid", read.message)
            assertEquals(read.message, write.message)
            assertTrue(calls.readBuffers.isEmpty())
            assertTrue(calls.writeBuffers.isEmpty())
        }
    }

    @Test
    fun `buffer reads copy only the packet into the requested destination range`() {
        val calls = FakeLinuxTunCalls(readResult = 3, readAction = { bytes ->
            bytes[0] = 9
            bytes[1] = 8
            bytes[2] = 7
        })
        val device = LinuxTunDevice("ozero-test", 4, calls)
        val destination = ByteArray(7) { 1 }

        assertEquals(3, device.readPacket(destination, offset = 2, length = 4))
        assertArrayEquals(byteArrayOf(1, 1, 9, 8, 7, 1, 1), destination)
        assertNotSame(destination, calls.readBuffers.single())
        assertEquals(4, calls.readLengths.single())
    }

    @Test
    fun `buffer reads accept an exact destination range without staging allocation`() {
        val calls = FakeLinuxTunCalls(readResult = 2, readAction = { bytes ->
            bytes[0] = 4
            bytes[1] = 5
        })
        val device = LinuxTunDevice("ozero-test", 4, calls)
        val destination = ByteArray(2)

        assertEquals(2, device.readPacket(destination))
        assertSame(destination, calls.readBuffers.single())
        assertArrayEquals(byteArrayOf(4, 5), destination)
    }

    @Test
    fun `read rejects invalid ranges before calling native code`() {
        val calls = FakeLinuxTunCalls()
        val device = LinuxTunDevice("ozero-test", 4, calls)

        listOf(
            { device.readPacket(ByteArray(2), offset = -1, length = 1) },
            { device.readPacket(ByteArray(2), offset = 0, length = 0) },
            { device.readPacket(ByteArray(2), offset = 1, length = 2) },
        ).forEach { invalidRead ->
            assertThrows(IllegalArgumentException::class.java) { invalidRead() }
        }
        assertTrue(calls.readBuffers.isEmpty())
    }

    @Test
    fun `read rejects native lengths larger than the requested buffer`() {
        val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(readResult = 4))

        assertThrows(IOException::class.java) {
            device.readPacket(ByteArray(3), length = 3)
        }
    }

    @Test
    fun `EAGAIN reads are returned as an empty queue`() {
        val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(readFailure = nativeFailure(11)))

        assertEquals(0, device.readPacket(ByteArray(8)))
    }

    @Test
    fun `other native read failures preserve the operation and errno`() {
        val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(readFailure = nativeFailure(5)))

        val failure = assertThrows(IOException::class.java) {
            device.readPacket(ByteArray(8))
        }

        assertEquals("read TUN packet failed: native error 5", failure.message)
        assertEquals(5, failure.cause?.let { nativeErrorCode(it) })
    }

    @Test
    fun `writes accept only complete non-empty packets within the supported size`() {
        val calls = FakeLinuxTunCalls()
        val device = LinuxTunDevice("ozero-test", 4, calls)
        val packet = byteArrayOf(1, 2, 3)

        device.writePacket(packet)

        assertSame(packet, calls.writeBuffers.single())
        assertEquals(3, calls.writeLengths.single())
        assertThrows(IllegalArgumentException::class.java) { device.writePacket(byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { device.writePacket(ByteArray(65_576)) }
        assertEquals(1, calls.writeBuffers.size)
    }

    @Test
    fun `offset writes copy the selected packet range before native write`() {
        val calls = FakeLinuxTunCalls()
        val device = LinuxTunDevice("ozero-test", 4, calls)
        val source = byteArrayOf(0, 3, 4, 5, 0)

        assertEquals(3, device.writePacket(source, offset = 1, length = 3))

        assertNotSame(source, calls.writeBuffers.single())
        assertArrayEquals(byteArrayOf(3, 4, 5), calls.writeBuffers.single())
        assertEquals(3, calls.writeLengths.single())
    }

    @Test
    fun `writes reject invalid ranges before native call`() {
        val calls = FakeLinuxTunCalls()
        val device = LinuxTunDevice("ozero-test", 4, calls)

        listOf(
            { device.writePacket(byteArrayOf(1), offset = -1, length = 1) },
            { device.writePacket(byteArrayOf(1), offset = 0, length = 0) },
            { device.writePacket(byteArrayOf(1), offset = 1, length = 1) },
        ).forEach { invalidWrite ->
            assertThrows(IllegalArgumentException::class.java) { invalidWrite() }
        }
        assertTrue(calls.writeBuffers.isEmpty())
    }

    @Test
    fun `partial packet writes fail instead of reporting success`() {
        val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(writeResult = 2))

        val failure = assertThrows(IOException::class.java) {
            device.writePacket(byteArrayOf(1, 2, 3))
        }

        assertEquals("TUN write accepted only part of a packet", failure.message)
    }

    @Test
    fun `native write failures retain errno mapping and cause`() {
        val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(writeFailure = nativeFailure(13)))

        val failure = assertThrows(IOException::class.java) {
            device.writePacket(byteArrayOf(1))
        }

        assertEquals(
            "write TUN packet failed: permission denied; grant access to /dev/net/tun and CAP_NET_ADMIN",
            failure.message,
        )
        assertEquals(13, failure.cause?.let { nativeErrorCode(it) })
    }

    @Test
    fun `close is idempotent and disables packet I O`() {
        val calls = FakeLinuxTunCalls()
        val device = LinuxTunDevice("ozero-test", 4, calls)

        device.close()
        device.close()

        assertFalse(device.isOpen)
        assertEquals(listOf(4), calls.closedDescriptors)
        assertThrows(IllegalStateException::class.java) { device.readPacket(ByteArray(1)) }
        assertThrows(IllegalStateException::class.java) { device.writePacket(byteArrayOf(1)) }
    }

    @Test
    fun `close marks device closed even when native close fails`() {
        val calls = FakeLinuxTunCalls(closeFailure = nativeFailure(19))
        val device = LinuxTunDevice("ozero-test", 4, calls)

        val failure = assertThrows(IOException::class.java) { device.close() }

        assertEquals("close TUN device failed: the Linux TUN device is not supported by this kernel", failure.message)
        assertFalse(device.isOpen)
        device.close()
        assertEquals(listOf(4), calls.closedDescriptors)
    }

    @Test
    fun `native error mapping distinguishes permission missing device unsupported kernel and unknown errno`() {
        val expected = mapOf(
            1 to "permission denied; grant access to /dev/net/tun and CAP_NET_ADMIN",
            2 to "the Linux TUN device is unavailable",
            19 to "the Linux TUN device is not supported by this kernel",
            95 to "native error 95",
        )

        expected.forEach { (errno, detail) ->
            val device = LinuxTunDevice("ozero-test", 4, FakeLinuxTunCalls(readFailure = nativeFailure(errno)))
            val failure = assertThrows(IOException::class.java) { device.readPacket(ByteArray(1)) }
            assertEquals("read TUN packet failed: $detail", failure.message)
        }
    }

    @Test
    fun `provider rejects settings it cannot apply before opening a native device`() {
        val provider = LinuxTunProvider()

        listOf(
            TunnelOptions(addresses = listOf("10.0.0.1/24")),
            TunnelOptions(routes = listOf("0.0.0.0/0")),
            TunnelOptions(dnsServers = listOf("1.1.1.1")),
            TunnelOptions(mtu = TunnelOptions.DEFAULT_MTU + 1),
        ).forEach { options ->
            assertThrows(IllegalArgumentException::class.java) { provider.open(options) }
        }
    }

    @Test
    fun `open rejects unsupported operating systems before loading JNA`() {
        withOsName("Windows 11") {
            val failure = assertThrows(IllegalStateException::class.java) {
                LinuxTunDevice.open("ozero-test")
            }
            assertEquals("Linux TUN is unavailable on this operating system", failure.message)
        }
    }

    @Test
    fun `open validates interface names before loading JNA`() {
        withOsName("Linux") {
            listOf("", "name/invalid", "0123456789abcdef", "тест").forEach { name ->
                assertThrows(IllegalArgumentException::class.java) { LinuxTunDevice.open(name) }
            }
        }
    }

    @Test
    fun `provider forwards an otherwise supported request to the tunnel opener`() {
        withOsName("Linux") {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                LinuxTunProvider().open(TunnelOptions(name = "invalid/name"))
            }
            assertEquals("Linux TUN interface name must be 1 to 15 ASCII characters", failure.message)
        }
    }

    private fun withOsName(osName: String, action: () -> Unit) {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", osName)
            action()
        } finally {
            if (originalOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
        }
    }

    private class FakeLinuxTunCalls(
        private val readResult: Int = 4,
        private val readAction: ((ByteArray) -> Unit)? = null,
        private val writeResult: Int? = null,
        private val readFailure: RuntimeException? = null,
        private val writeFailure: RuntimeException? = null,
        private val closeFailure: RuntimeException? = null,
    ) : LinuxTunCalls {
        val readBuffers = mutableListOf<ByteArray>()
        val readLengths = mutableListOf<Int>()
        val writeBuffers = mutableListOf<ByteArray>()
        val writeLengths = mutableListOf<Int>()
        val closedDescriptors = mutableListOf<Int>()
        private var sequence = 0

        override fun read(descriptor: Int, packet: ByteArray, length: Int): Int {
            readFailure?.let { throw it }
            readBuffers += packet
            readLengths += length
            val action = readAction
            if (action == null) {
                sequence++
                repeat(minOf(4, packet.size)) { index -> packet[index] = (sequence + index).toByte() }
            } else {
                action(packet)
            }
            return readResult
        }

        override fun write(descriptor: Int, packet: ByteArray, length: Int): Int {
            writeFailure?.let { throw it }
            writeBuffers += packet
            writeLengths += length
            return writeResult ?: length
        }

        override fun close(descriptor: Int): Int {
            closedDescriptors += descriptor
            closeFailure?.let { throw it }
            return 0
        }
    }

    private fun nativeFailure(errorCode: Int): RuntimeException {
        val type = Class.forName("ru.ozero.desktop.vpn.linux.NativeCallFailure")
        val constructor: Constructor<*> = type.getDeclaredConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            Throwable::class.java,
        )
        constructor.isAccessible = true
        return constructor.newInstance("test", errorCode, IOException("native failure")) as RuntimeException
    }

    private fun nativeErrorCode(failure: Throwable): Int? {
        val method = failure.javaClass.getDeclaredMethod("getErrorCode")
        method.isAccessible = true
        return method.invoke(failure) as Int
    }
}
