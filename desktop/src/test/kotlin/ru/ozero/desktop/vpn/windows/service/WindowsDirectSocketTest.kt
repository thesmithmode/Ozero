package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.Native
import com.sun.jna.ptr.IntByReference
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsDirectSocketTest {
    @Test
    fun `failed native connect never enables traffic and can be retried`() {
        val api = FakeWinsock().apply { connectError = 10061 }
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        try {
            assertThrows(IOException::class.java) { socket.connect() }
            assertThrows(IllegalStateException::class.java) { socket.write(byteArrayOf(1), 0, 1) }
            assertTrue(api.sent.isEmpty())
            api.connectError = 0
            socket.connect()
            socket.write(byteArrayOf(2), 0, 1)
            assertEquals(listOf<Byte>(2), api.sent)
        } finally {
            socket.close()
        }
    }

    @Test
    fun `invalid native stream counts fail before data is delivered`() {
        val api = FakeWinsock()
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        try {
            socket.connect()
            val buffer = ByteArray(4) { 7 }
            api.forcedReceiveCount = 5
            assertThrows(IOException::class.java) { socket.read(buffer, 0, buffer.size) }
            assertEquals(listOf<Byte>(7, 7, 7, 7), buffer.toList())
            api.forcedSendCount = 5
            assertThrows(IOException::class.java) { socket.write(buffer, 0, buffer.size) }
            api.forcedSendCount = 0
            assertThrows(IOException::class.java) { socket.write(buffer, 0, buffer.size) }
            assertTrue(api.sent.isEmpty())
        } finally {
            socket.close()
        }
    }

    @Test
    fun `stream I O requires an active connection and validates buffer bounds`() {
        val api = FakeWinsock()
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        val data = ByteArray(4)
        try {
            assertThrows(IllegalStateException::class.java) { socket.read(data, 0, 1) }
            assertThrows(IllegalStateException::class.java) { socket.write(data, 0, 1) }
            assertThrows(IllegalStateException::class.java) { socket.shutdownWrite() }
            assertThrows(IndexOutOfBoundsException::class.java) { socket.read(data, -1, 1) }
            assertThrows(IndexOutOfBoundsException::class.java) { socket.write(data, 3, 2) }
            socket.connect()
            assertThrows(IllegalStateException::class.java) { socket.connect() }
            socket.shutdown()
            assertThrows(IllegalStateException::class.java) { socket.read(data, 0, 1) }
            assertThrows(IllegalStateException::class.java) { socket.write(data, 0, 1) }
        } finally {
            socket.close()
        }
    }

    @Test
    fun `unverified socket binding is rejected before any outbound flow is authorized`() {
        for (stage in listOf(
            "exclusive-disabled", "bad-family", "bad-address", "bad-size", "zero-port", "query-error", "query-short",
        )) {
            val api = FakeWinsock().apply { failureAt = stage }
            var authorized = false
            assertThrows(Exception::class.java) {
                WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) { authorized = true }
            }
            assertFalse(authorized, stage)
            assertEquals(listOf("socket-close", "cleanup"), api.events.takeLast(2), stage)
        }
    }

    @Test
    fun `setup failures close only resources that were acquired`() {
        val expected = mapOf(
            "startup" to listOf("startup"),
            "socket" to listOf("startup", "socket", "cleanup"),
            "exclusive" to listOf("startup", "socket", "exclusive", "socket-close", "cleanup"),
            "interface" to listOf("startup", "socket", "exclusive", "interface", "socket-close", "cleanup"),
            "nonblocking" to listOf(
                "startup", "socket", "exclusive", "interface", "nonblocking", "socket-close", "cleanup",
            ),
        )
        for ((stage, events) in expected) {
            val api = FakeWinsock().apply { failureAt = stage }
            assertThrows(IOException::class.java) {
                WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {
                    error("No traffic may be authorized after setup failure")
                }
            }
            assertEquals(events, api.events, stage)
        }
    }

    @Test
    fun `unconnected Winsock shutdown uses the saved native error and still releases the socket`() {
        val api = FakeWinsock().apply { shutdownError = 10057 }
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        socket.close()
        assertEquals(listOf("shutdown", "socket-close", "cleanup"), api.events.takeLast(3))
    }

    @Test
    fun `bind verifies exclusive source and interface before permitting and connecting`() {
        val api = FakeWinsock()
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {
            api.events += "validated"
        }
        assertEquals(42, socket.flow.interfaceIndex)
        assertEquals(50_000, socket.flow.localPort)
        val permit = object : WindowsDirectPermit {
            override fun install(socket: WindowsDirectBoundSocket) {
                api.events += "permit"
            }
            override fun close() {
                api.events += "permit-close"
            }
        }
        val lease = WindowsDirectFlowLease.start(socket, permit)
        lease.close()
        assertEquals(
            listOf(
                "startup", "socket", "exclusive", "interface", "nonblocking", "bind", "interface-query",
                "exclusive-query", "getsockname", "validated", "permit", "connect", "shutdown", "permit-close",
                "socket-close", "cleanup",
            ),
            api.events,
        )
        assertEquals(Integer.reverseBytes(42), api.interfaceValue)
    }

    @Test
    fun `interface mismatch rejects socket before permission and releases resources`() {
        val api = FakeWinsock().apply { reportedInterface = 43 }
        assertThrows(IOException::class.java) {
            WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) { error("must not validate") }
        }
        assertTrue("bind" in api.events)
        assertEquals(listOf("socket-close", "cleanup"), api.events.takeLast(2))
    }

    @Test
    fun `IPv6 binds the paired IPv6 index in host order and keeps the physical guard index`() {
        val api = FakeWinsock().apply { reportedInterface = 77 }
        val socket = WindowsDirectSocket.openBound(
            api, 42, "2606:4700:4700::1001", "2606:4700:4700::1111", 53,
            WindowsDirectTransport.UDP, socketIndex = 77,
        ) {}
        try {
            assertEquals(42, socket.flow.interfaceIndex)
            assertEquals(77, api.interfaceValue)
            assertEquals(41, api.interfaceLevel)
            socket.connect()
            assertEquals(28, api.lastAddressLength)
        } finally {
            socket.close()
        }
    }

    @Test
    fun `nonpublic or nonnumeric destination is rejected before Winsock setup`() {
        for (destination in listOf("127.0.0.1", "192.0.2.1", "example.invalid")) {
            val api = FakeWinsock()
            assertThrows(IllegalArgumentException::class.java) {
                WindowsDirectSocket.openBound(api, 42, "192.168.1.10", destination, 443) {}
            }
            assertTrue(api.events.isEmpty())
        }
    }

    @Test
    fun `failed socket cleanup is retained and retried after unsuccessful bind`() {
        val api = FakeWinsock().apply {
            bindFailure = true
            closeFailure = true
        }
        val failure = assertThrows(WindowsDirectFlowStartFailure::class.java) {
            WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        }
        assertEquals("socket-close", api.events.last())
        api.closeFailure = false
        failure.retained.close()
        assertEquals(listOf("socket-close", "socket-close", "cleanup"), api.events.takeLast(3))
    }

    @Test
    fun `shutdown cancels a pending connect before socket close`() {
        val api = FakeWinsock().apply { pendingConnect = true }
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit { runCatching(socket::connect) }
            assertTrue(api.selectEntered.await(5, TimeUnit.SECONDS))
            socket.shutdown()
            future.get(5, TimeUnit.SECONDS)
            socket.close()
            assertTrue(api.events.indexOf("shutdown") < api.events.indexOf("socket-close"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `connected socket forwards bounded data and completes partial sends`() {
        val api = FakeWinsock().apply {
            received = byteArrayOf(3, 4, 5)
            sendLimit = 2
        }
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        try {
            socket.connect()
            val destination = ByteArray(8)
            assertEquals(3, socket.read(destination, 2, 3))
            assertEquals(listOf<Byte>(3, 4, 5), destination.slice(2..4))
            socket.write(byteArrayOf(10, 11, 12, 13, 14), 0, 5)
            assertEquals(listOf<Byte>(10, 11, 12, 13, 14), api.sent)
            assertEquals(-1, socket.read(destination, 0, destination.size))
        } finally {
            socket.close()
        }
    }

    @Test
    fun `UDP preserves each datagram and rejects a partial native send`() {
        val api = FakeWinsock().apply { received = byteArrayOf(3, 4, 5) }
        val socket = WindowsDirectSocket.openBound(
            api, 42, "192.168.1.10", "8.8.8.8", 53, WindowsDirectTransport.UDP,
        ) {}
        try {
            socket.connect()
            val response = ByteArray(65_507)
            assertEquals(3, socket.receiveDatagram(response))
            assertEquals(listOf<Byte>(3, 4, 5), response.slice(0..2))
            assertEquals(0, socket.receiveDatagram(response))
            socket.sendDatagram(byteArrayOf())
            socket.sendDatagram(byteArrayOf(10, 11, 12))
            assertEquals(listOf<Byte>(10, 11, 12), api.sent)
            api.sendLimit = 2
            assertThrows(IOException::class.java) { socket.sendDatagram(byteArrayOf(20, 21, 22)) }
            assertEquals(listOf<Byte>(10, 11, 12, 20, 21), api.sent)
            assertThrows(IllegalArgumentException::class.java) { socket.read(response, 0, 1) }
        } finally {
            socket.close()
        }
    }

    @Test
    fun `UDP receive errors fail without publishing data and socket remains closable`() {
        val api = FakeWinsock().apply { receiveError = 10040 }
        val socket = WindowsDirectSocket.openBound(
            api, 42, "192.168.1.10", "8.8.8.8", 53, WindowsDirectTransport.UDP,
        ) {}
        try {
            socket.connect()
            val response = ByteArray(65_507) { 42 }
            assertThrows(IOException::class.java) { socket.receiveDatagram(response) }
            assertTrue(response.all { it == 42.toByte() })
            api.receiveError = 0
            api.received = byteArrayOf(7, 8)
            assertEquals(2, socket.receiveDatagram(response))
        } finally {
            socket.close()
        }
        assertEquals(listOf("shutdown", "socket-close", "cleanup"), api.events.takeLast(3))
    }

    @Test
    fun `shutdown and Winsock cleanup failures retain each later stage for retry`() {
        val api = FakeWinsock().apply { shutdownError = 10013 }
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        assertThrows(IOException::class.java) { socket.close() }
        assertEquals("shutdown", api.events.last())
        api.shutdownError = 0
        api.cleanupFailure = true
        assertThrows(IOException::class.java) { socket.close() }
        assertEquals(listOf("shutdown", "socket-close", "cleanup"), api.events.takeLast(3))
        api.cleanupFailure = false
        socket.close()
        assertEquals(1, api.events.count { it == "socket-close" })
        assertEquals(2, api.events.count { it == "cleanup" })
    }

    private class FakeWinsock : WindowsDirectWinsock {
        val events = mutableListOf<String>()
        var interfaceValue = 0
        var interfaceLevel = -1
        var lastAddressLength = 0
        private var family = 0
        private var boundAddress = byteArrayOf()
        var reportedInterface = 42
        var bindFailure = false
        var failureAt: String? = null
        var closeFailure = false
        var cleanupFailure = false
        var pendingConnect = false
        var connectError = 0
        var shutdownError = 0
        var received = byteArrayOf()
        var receiveError = 0
        var forcedReceiveCount: Int? = null
        var forcedSendCount: Int? = null
        var sendLimit = Int.MAX_VALUE
        val sent = mutableListOf<Byte>()
        val selectEntered = CountDownLatch(1)
        private val selectReleased = CountDownLatch(1)
        private val socket = Pointer.createConstant(1234)
        override fun wsaStartup(version: Int, data: Pointer): Int {
            events += "startup"
            return if (failureAt == "startup") 10091 else 0
        }
        override fun wsaCleanup(): Int {
            events += "cleanup"
            return if (cleanupFailure) -1 else 0
        }
        override fun socket(family: Int, type: Int, protocol: Int): Pointer? {
            events += "socket"
            this.family = family
            return if (failureAt == "socket") null else socket
        }
        override fun setsockopt(socket: Pointer, level: Int, option: Int, value: Pointer, length: Int): Int {
            if (level == 0 || level == 41) {
                events += "interface"
                interfaceValue = value.getInt(0)
                interfaceLevel = level
            } else {
                events += "exclusive"
            }
            return if (failureAt == events.last()) -1 else 0
        }
        override fun getsockopt(socket: Pointer, level: Int, option: Int, value: Pointer, length: IntByReference): Int {
            if (level == 0 || level == 41) {
                events += "interface-query"
                value.setInt(0, reportedInterface)
            } else {
                events += "exclusive-query"
                value.setInt(0, if (failureAt == "exclusive-disabled") 0 else 1)
            }
            if (failureAt == "query-short") length.value = 3
            return if (failureAt == "query-error") -1 else 0
        }
        override fun ioctlsocket(socket: Pointer, command: Int, value: IntByReference): Int {
            events += "nonblocking"
            return if (failureAt == "nonblocking") -1 else 0
        }
        override fun bind(socket: Pointer, address: Pointer, length: Int): Int {
            events += "bind"
            boundAddress = address.getByteArray(if (family == 23) 8 else 4, if (family == 23) 16 else 4)
            return if (bindFailure) -1 else 0
        }
        override fun getsockname(socket: Pointer, address: Pointer, length: IntByReference): Int {
            events += "getsockname"
            address.setShort(0, (if (failureAt == "bad-family") 99 else family).toShort())
            address.setShort(2, java.lang.Short.reverseBytes(if (failureAt == "zero-port") 0 else 50_000.toShort()))
            address.write(if (family == 23) 8 else 4, boundAddress, 0, boundAddress.size)
            if (failureAt == "bad-address") address.setByte(if (family == 23) 8 else 4, 1)
            if (failureAt == "bad-size") length.value -= 1
            return 0
        }
        override fun connect(socket: Pointer, address: Pointer, length: Int): Int {
            events += "connect"
            lastAddressLength = length
            if (pendingConnect || connectError != 0) Native.setLastError(if (pendingConnect) 10035 else connectError)
            return if (pendingConnect || connectError != 0) -1 else 0
        }
        override fun select(count: Int, read: Pointer?, write: Pointer?, except: Pointer?, timeout: Pointer): Int {
            selectEntered.countDown()
            selectReleased.await(5, TimeUnit.SECONDS)
            return 0
        }
        override fun recv(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int {
            forcedReceiveCount?.let { return it }
            if (receiveError != 0) {
                Native.setLastError(receiveError)
                return -1
            }
            if (received.isEmpty()) return 0
            val count = minOf(length, received.size)
            buffer.write(0, received, 0, count)
            received = received.copyOfRange(count, received.size)
            return count
        }
        override fun send(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int {
            forcedSendCount?.let { return it }
            val count = minOf(length, sendLimit)
            sent += buffer.getByteArray(0, count).toList()
            return count
        }
        override fun shutdown(socket: Pointer, how: Int): Int {
            events += "shutdown"
            selectReleased.countDown()
            if (shutdownError != 0) {
                Native.setLastError(shutdownError)
                return -1
            }
            return 0
        }
        override fun closesocket(socket: Pointer): Int {
            events += "socket-close"
            return if (closeFailure) -1 else 0
        }
    }
}
