package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.Native
import com.sun.jna.ptr.IntByReference
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsDirectSocketTest {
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

    @Test
    fun `pending connect checks socket result after readiness and does not treat refusal as connected`() {
        for (nativeError in listOf(0, 10061)) {
            val backing = FakeWinsock().apply { pendingConnect = true }
            var polls = 0
            var resultQueries = 0
            val api = object : WindowsDirectWinsock by backing {
                override fun select(
                    count: Int,
                    read: Pointer?,
                    write: Pointer?,
                    except: Pointer?,
                    timeout: Pointer,
                ): Int {
                    assertTrue(read == null && write != null)
                    except?.setInt(0, 0)
                    return if (++polls == 1) 0 else 1
                }

                override fun getsockopt(
                    socket: Pointer,
                    level: Int,
                    option: Int,
                    value: Pointer,
                    length: IntByReference,
                ): Int {
                    if (option != 0x1007) return backing.getsockopt(socket, level, option, value, length)
                    resultQueries++
                    value.setInt(0, nativeError)
                    return 0
                }
            }
            WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}.use { socket ->
                if (nativeError == 0) {
                    socket.connect()
                    assertEquals(-1, socket.read(ByteArray(1), 0, 1))
                } else {
                    val failure = assertThrows(IOException::class.java) { socket.connect() }
                    assertEquals("Direct TCP connect failed (10061)", failure.message)
                    assertThrows(IllegalStateException::class.java) { socket.read(ByteArray(1), 0, 1) }
                }
                assertEquals(2, polls)
                assertEquals(1, resultQueries)
            }
            assertEquals(listOf("shutdown", "socket-close", "cleanup"), backing.events.takeLast(3))
        }
    }

    @Test
    fun `stream retries would-block reads and writes only after the matching readiness poll`() {
        val backing = FakeWinsock().apply { received = byteArrayOf(21, 22) }
        val polls = mutableListOf<String>()
        var reads = 0
        var writes = 0
        val api = object : WindowsDirectWinsock by backing {
            override fun recv(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int {
                if (++reads > 1) return backing.recv(socket, buffer, length, flags)
                Native.setLastError(10035)
                return -1
            }

            override fun send(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int {
                if (++writes > 1) return backing.send(socket, buffer, length, flags)
                Native.setLastError(10035)
                return -1
            }

            override fun select(count: Int, read: Pointer?, write: Pointer?, except: Pointer?, timeout: Pointer): Int {
                assertTrue((read == null) != (write == null))
                polls += if (read != null) "read" else "write"
                except?.setInt(0, 0)
                return 1
            }
        }
        WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}.use { socket ->
            socket.connect()
            val response = ByteArray(3)
            assertEquals(2, socket.read(response, 1, 2))
            socket.write(byteArrayOf(99, 32, 33), 1, 2)
            assertEquals(listOf<Byte>(0, 21, 22), response.toList())
            assertEquals(listOf<Byte>(32, 33), backing.sent)
            assertEquals(listOf("read", "write"), polls)
        }
    }

    @Test
    fun `write shutdown preserves inbound data and failures do not lose the cleanup path`() {
        val backing = FakeWinsock().apply { received = byteArrayOf(7) }
        val howValues = mutableListOf<Int>()
        var refuseHalfClose = true
        val api = object : WindowsDirectWinsock by backing {
            override fun shutdown(socket: Pointer, how: Int): Int {
                howValues += how
                if (how == 1 && refuseHalfClose) {
                    Native.setLastError(10013)
                    return -1
                }
                return backing.shutdown(socket, how)
            }
        }
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        socket.use {
            socket.connect()
            assertThrows(IOException::class.java) { socket.shutdownWrite() }
            refuseHalfClose = false
            socket.shutdownWrite()
            val response = ByteArray(1)
            assertEquals(1, socket.read(response, 0, response.size))
            assertEquals(7.toByte(), response.single())
        }
        socket.close()
        assertEquals(listOf(1, 1, 2), howValues)
        assertEquals(1, backing.events.count { it == "socket-close" })
        assertEquals(1, backing.events.count { it == "cleanup" })
    }

    @Test
    fun `close interrupts a blocked read before releasing the native socket`() {
        val backing = FakeWinsock()
        val readWaiting = CountDownLatch(1)
        val shutdownCalled = CountDownLatch(1)
        val resumeRead = CountDownLatch(1)
        val handleClosed = CountDownLatch(1)
        val api = object : WindowsDirectWinsock by backing {
            override fun recv(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int {
                Native.setLastError(10035)
                return -1
            }

            override fun select(count: Int, read: Pointer?, write: Pointer?, except: Pointer?, timeout: Pointer): Int {
                readWaiting.countDown()
                check(resumeRead.await(3, TimeUnit.SECONDS))
                return 0
            }

            override fun shutdown(socket: Pointer, how: Int): Int {
                shutdownCalled.countDown()
                return backing.shutdown(socket, how)
            }

            override fun closesocket(socket: Pointer): Int {
                handleClosed.countDown()
                return backing.closesocket(socket)
            }
        }
        val socket = WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {}
        val executor = Executors.newFixedThreadPool(2)
        try {
            socket.connect()
            val reader = executor.submit<Int> { socket.read(ByteArray(1), 0, 1) }
            assertTrue(readWaiting.await(3, TimeUnit.SECONDS))
            val closer = executor.submit { socket.close() }
            assertTrue(shutdownCalled.await(3, TimeUnit.SECONDS))
            assertEquals(1L, handleClosed.count)
            resumeRead.countDown()
            val cancellation = assertThrows(ExecutionException::class.java) { reader.get(3, TimeUnit.SECONDS) }
            assertTrue(cancellation.cause is IllegalStateException)
            closer.get(3, TimeUnit.SECONDS)
            assertEquals(0L, handleClosed.count)
        } finally {
            resumeRead.countDown()
            try {
                socket.close()
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `failed Winsock startup does not try to create or release a native handle`() {
        val backing = FakeWinsock()
        val api = object : WindowsDirectWinsock by backing {
            override fun wsaStartup(version: Int, data: Pointer): Int {
                backing.events += "startup"
                return 10091
            }
        }
        val failure = assertThrows(IOException::class.java) {
            WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {
                error("Startup did not succeed")
            }
        }
        assertEquals("Winsock startup failed (10091)", failure.message)
        assertEquals(listOf("startup"), backing.events)
    }

    @Test
    fun `missing socket handle only releases Winsock and retains a failed cleanup for retry`() {
        for (invalidHandle in listOf(null, Pointer.createConstant(-1L))) {
            val backing = FakeWinsock().apply { cleanupFailure = true }
            val api = object : WindowsDirectWinsock by backing {
                override fun socket(family: Int, type: Int, protocol: Int): Pointer? {
                    backing.events += "socket"
                    Native.setLastError(10055)
                    return invalidHandle
                }
            }
            val failure = assertThrows(WindowsDirectFlowStartFailure::class.java) {
                WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {
                    error("No handle was acquired")
                }
            }
            assertEquals(listOf("startup", "socket", "cleanup"), backing.events)
            assertEquals(1, failure.cause?.suppressed?.size)
            backing.cleanupFailure = false
            failure.retained.close()
            failure.retained.close()
            assertEquals(listOf("startup", "socket", "cleanup", "cleanup"), backing.events)
        }
    }

    @Test
    fun `inconsistent native binding results close the handle before publishing any flow`() {
        for (fault in BindingFault.entries) {
            val backing = FakeWinsock()
            val api = object : WindowsDirectWinsock by backing {
                override fun setsockopt(
                    socket: Pointer,
                    level: Int,
                    option: Int,
                    value: Pointer,
                    length: Int,
                ): Int = if (fault == BindingFault.OPTION_WRITE) {
                    -1
                } else {
                    backing.setsockopt(socket, level, option, value, length)
                }

                override fun ioctlsocket(socket: Pointer, command: Int, value: IntByReference): Int =
                    if (fault == BindingFault.NONBLOCKING) -1 else backing.ioctlsocket(socket, command, value)

                override fun getsockopt(
                    socket: Pointer,
                    level: Int,
                    option: Int,
                    value: Pointer,
                    length: IntByReference,
                ): Int {
                    val result = backing.getsockopt(socket, level, option, value, length)
                    if (fault == BindingFault.OPTION_SIZE) length.value = 0
                    if (fault == BindingFault.NOT_EXCLUSIVE && level != 0) value.setInt(0, 0)
                    return result
                }

                override fun getsockname(socket: Pointer, address: Pointer, length: IntByReference): Int {
                    val result = backing.getsockname(socket, address, length)
                    return when (fault) {
                        BindingFault.BOUND_ADDRESS_UNAVAILABLE -> -1
                        BindingFault.BOUND_ADDRESS_LENGTH -> result.also { length.value = 8 }
                        BindingFault.BOUND_ADDRESS_FAMILY -> result.also { address.setShort(0, 23) }
                        BindingFault.BOUND_ADDRESS_SOURCE -> result.also { address.setByte(4, 10) }
                        else -> result
                    }
                }
            }
            assertThrows(IOException::class.java) {
                WindowsDirectSocket.openBound(api, 42, "192.168.1.10", "8.8.8.8", 443) {
                    error("Unverified native binding must not be published: $fault")
                }
            }
            assertEquals(listOf("socket-close", "cleanup"), backing.events.takeLast(2), fault.name)
        }
    }

    private enum class BindingFault {
        OPTION_WRITE,
        NONBLOCKING,
        OPTION_SIZE,
        NOT_EXCLUSIVE,
        BOUND_ADDRESS_UNAVAILABLE,
        BOUND_ADDRESS_LENGTH,
        BOUND_ADDRESS_FAMILY,
        BOUND_ADDRESS_SOURCE,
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
        var closeFailure = false
        var cleanupFailure = false
        var pendingConnect = false
        var shutdownError = 0
        var received = byteArrayOf()
        var receiveError = 0
        var sendLimit = Int.MAX_VALUE
        val sent = mutableListOf<Byte>()
        val selectEntered = CountDownLatch(1)
        private val selectReleased = CountDownLatch(1)
        private val socket = Pointer.createConstant(1234)
        override fun wsaStartup(version: Int, data: Pointer): Int {
            events += "startup"
            return 0
        }
        override fun wsaCleanup(): Int {
            events += "cleanup"
            return if (cleanupFailure) -1 else 0
        }
        override fun socket(family: Int, type: Int, protocol: Int): Pointer {
            events += "socket"
            this.family = family
            return socket
        }
        override fun setsockopt(socket: Pointer, level: Int, option: Int, value: Pointer, length: Int): Int {
            if (level == 0 || level == 41) {
                events += "interface"
                interfaceValue = value.getInt(0)
                interfaceLevel = level
            } else {
                events += "exclusive"
            }
            return 0
        }
        override fun getsockopt(socket: Pointer, level: Int, option: Int, value: Pointer, length: IntByReference): Int {
            if (level == 0 || level == 41) {
                events += "interface-query"
                value.setInt(0, reportedInterface)
            } else {
                events += "exclusive-query"
                value.setInt(0, 1)
            }
            return 0
        }
        override fun ioctlsocket(socket: Pointer, command: Int, value: IntByReference): Int {
            events += "nonblocking"
            return 0
        }
        override fun bind(socket: Pointer, address: Pointer, length: Int): Int {
            events += "bind"
            boundAddress = address.getByteArray(if (family == 23) 8 else 4, if (family == 23) 16 else 4)
            return if (bindFailure) -1 else 0
        }
        override fun getsockname(socket: Pointer, address: Pointer, length: IntByReference): Int {
            events += "getsockname"
            address.setShort(0, family.toShort())
            address.setShort(2, java.lang.Short.reverseBytes(50_000.toShort()))
            address.write(if (family == 23) 8 else 4, boundAddress, 0, boundAddress.size)
            return 0
        }
        override fun connect(socket: Pointer, address: Pointer, length: Int): Int {
            events += "connect"
            lastAddressLength = length
            if (pendingConnect) Native.setLastError(10035)
            return if (pendingConnect) -1 else 0
        }
        override fun select(count: Int, read: Pointer?, write: Pointer?, except: Pointer?, timeout: Pointer): Int {
            selectEntered.countDown()
            selectReleased.await(5, TimeUnit.SECONDS)
            return 0
        }
        override fun recv(socket: Pointer, buffer: Pointer, length: Int, flags: Int): Int {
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
