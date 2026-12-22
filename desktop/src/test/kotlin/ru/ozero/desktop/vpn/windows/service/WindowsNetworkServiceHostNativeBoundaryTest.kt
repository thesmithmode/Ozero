package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceHostNativeBoundaryTest {
    @Test
    fun `shutdown disconnects only a currently open handle`() {
        val guard = WindowsActivePipeGuard()
        val first = Pointer(101)
        val replacement = Pointer(102)
        val events = mutableListOf<String>()
        guard.publish(first)
        guard.disconnectCurrent { events += "disconnect-first" }
        guard.close(first) { events += "close-first" }
        guard.disconnectCurrent { events += "stale-disconnect" }
        guard.publish(replacement)
        guard.disconnectCurrent { events += "disconnect-current" }
        guard.close(replacement) { events += "close-current" }
        assertEquals(
            listOf("disconnect-first", "close-first", "disconnect-current", "close-current"),
            events,
        )
    }

    @Test
    fun `handshake polling stops without probing absent or cancelled pipes`() {
        val calls = FakeNativeCalls()
        val host = WindowsNetworkServiceHost.WinApi(calls)
        assertTrue(host.handshakeCancelled())
        assertEquals(0, calls.kernelIntCalls)
        calls.onKernelInt = { name, args ->
            assertEquals("PeekNamedPipe", name)
            assertEquals(pipe, args.first())
            1
        }
        assertFalse(host.handshakeCancelled(pipe))
        calls.onKernelInt = { _, _ -> 0 }
        calls.errorCode = ERROR_BROKEN_PIPE
        assertTrue(host.handshakeCancelled(pipe))
        host.requestStop()
        assertTrue(host.handshakeCancelled(pipe))
        assertEquals(2, calls.kernelIntCalls)
    }

    @Test
    fun `SCM dispatch reports native error only for a failed registration`() {
        for (result in listOf(0, 1)) {
            var errors = 0
            val calls = FakeNativeCalls().apply {
                onAdvapiInt = { name, args ->
                    assertEquals("StartServiceCtrlDispatcherW", name)
                    val table = args.single() as Pointer
                    assertEquals("OzeroNetworkBroker", table.getPointer(0).getWideString(0))
                    assertEquals(pipe, table.getPointer(Native.POINTER_SIZE.toLong()))
                    result
                }
                onLastError = {
                    errors++
                    1063
                }
            }
            val host = WindowsNetworkServiceHost.WinApi(calls, callbackPointer = { pipe })
            if (result == 0) {
                val failure = assertThrows(IllegalStateException::class.java) { host.runServiceDispatcher() }
                assertTrue(failure.message.orEmpty().contains("1063"))
            } else {
                host.runServiceDispatcher()
            }
            assertEquals(1 - result, errors)
        }
    }

    @Test
    fun `service entry starts recovery only after a real control handler handle is registered`() {
        for (handle in listOf(null, Pointer(0), Pointer(42))) {
            val calls = FakeNativeCalls()
            lateinit var main: WindowsNetworkServiceHost.WinApi.ServiceMain
            lateinit var control: WindowsNetworkServiceHost.WinApi.ControlHandler
            val states = mutableListOf<Int>()
            calls.onAdvapiPointer = { name, args ->
                assertEquals("RegisterServiceCtrlHandlerExW", name)
                assertEquals("OzeroNetworkBroker", (args[0] as Pointer).getWideString(0))
                assertEquals(Pointer(22), args[1])
                handle
            }
            calls.onAdvapiInt = { name, args ->
                when (name) {
                    "StartServiceCtrlDispatcherW" -> 1
                    "SetServiceStatus" -> {
                        assertEquals(handle, args[0])
                        val state = (args[1] as Pointer).getInt(4)
                        states += state
                        if (state == 2) throw StartupBoundary()
                        1
                    }
                    else -> error("Unexpected call: $name")
                }
            }
            val host = WindowsNetworkServiceHost.WinApi(calls, callbackPointer = {
                when (it) {
                    is WindowsNetworkServiceHost.WinApi.ServiceMain -> {
                        main = it
                        Pointer(21)
                    }
                    is WindowsNetworkServiceHost.WinApi.ControlHandler -> {
                        control = it
                        Pointer(22)
                    }
                    else -> error("Unexpected service callback")
                }
            })
            host.runServiceDispatcher()
            if (handle == Pointer(42)) {
                assertThrows(StartupBoundary::class.java) { main.invoke(0, pipe) }
                assertEquals(0, control.invoke(1, 0, null, null))
                assertTrue(host.handshakeCancelled(pipe))
                assertEquals(listOf(2, 3), states)
            } else {
                main.invoke(0, pipe)
                assertTrue(states.isEmpty())
            }
            assertEquals(0, calls.kernelIntCalls)
        }
    }

    private class StartupBoundary : RuntimeException()

    @Test
    fun `handshake check distinguishes disconnected broker owner from inaccessible pipe`() {
        val native = FakeNativeCalls().apply {
            onKernelInt = { name, args ->
                assertEquals("PeekNamedPipe", name)
                assertEquals(pipe, args.first())
                0
            }
        }
        val host = WindowsNetworkServiceHost.WinApi(native)
        for (code in listOf(ERROR_BROKEN_PIPE, 232, 233)) {
            native.errorCode = code
            assertTrue(host.handshakeCancelled(pipe))
        }
        native.errorCode = ERROR_ACCESS_DENIED
        assertFalse(host.handshakeCancelled(pipe))
        native.onKernelInt = { _, _ -> 1 }
        native.errorCode = ERROR_BROKEN_PIPE
        assertFalse(host.handshakeCancelled(pipe))
    }

    @Test
    fun `pipe client connection accepts immediate and already connected results`() {
        val immediate = FakeNativeCalls().apply {
            onKernelInt = { name, _ ->
                assertEquals("ConnectNamedPipe", name)
                1
            }
        }
        assertTrue(WindowsNetworkServiceHost.WinApi(immediate).awaitPipeClient(pipe))

        val raced = FakeNativeCalls().apply {
            onKernelInt = { name, _ ->
                assertEquals("ConnectNamedPipe", name)
                0
            }
            errorCode = ERROR_PIPE_CONNECTED
        }
        assertTrue(WindowsNetworkServiceHost.WinApi(raced).awaitPipeClient(pipe))
    }

    @Test
    fun `pipe client connection stops listening and rejects unrelated errors`() {
        lateinit var listeningHost: WindowsNetworkServiceHost.WinApi
        val listening = FakeNativeCalls().apply {
            onKernelInt = { _, _ -> 0 }
            onLastError = {
                listeningHost.requestStop()
                ERROR_PIPE_LISTENING
            }
        }
        listeningHost = WindowsNetworkServiceHost.WinApi(listening)
        assertFalse(listeningHost.awaitPipeClient(pipe))
        assertEquals(1, listening.kernelIntCalls)

        val failed = FakeNativeCalls().apply {
            onKernelInt = { _, _ -> 0 }
            errorCode = ERROR_ACCESS_DENIED
        }
        assertFalse(WindowsNetworkServiceHost.WinApi(failed).awaitPipeClient(pipe))

        val stopped = FakeNativeCalls()
        val stoppedHost = WindowsNetworkServiceHost.WinApi(stopped)
        stoppedHost.requestStop()
        assertFalse(stoppedHost.awaitPipeClient(pipe))
        assertEquals(0, stopped.kernelIntCalls)
    }

    @Test
    fun `service status skips absent handle and writes the full status for a registered service`() {
        val native = FakeNativeCalls()
        val host = WindowsNetworkServiceHost.WinApi(native)

        host.serviceStatus(state = 1, acceptedControls = 0, waitHint = 0)
        assertEquals(0, native.advapiIntCalls)

        host.statusHandle = Pointer(0x1234L)
        native.onAdvapiInt = { name, arguments ->
            assertEquals("SetServiceStatus", name)
            assertEquals(0x1234L, Pointer.nativeValue(arguments[0] as Pointer))
            val status = arguments[1] as Memory
            assertEquals(0x10, status.getInt(0))
            assertEquals(4, status.getInt(4))
            assertEquals(5, status.getInt(8))
            assertEquals(0, status.getInt(12))
            assertEquals(0, status.getInt(16))
            assertEquals(0, status.getInt(20))
            assertEquals(30_000, status.getInt(24))
            1
        }

        host.serviceStatus(state = 4, acceptedControls = 5, waitHint = 30_000)
        assertEquals(1, native.advapiIntCalls)
    }

    @Test
    fun `pipe read and write pass bytes through the injected native boundary`() {
        val native = FakeNativeCalls()
        val host = WindowsNetworkServiceHost.WinApi(native)
        native.onKernelInt = { name, arguments ->
            assertEquals("ReadFile", name)
            val payload = byteArrayOf(0x11, 0x22)
            (arguments[1] as Memory).write(0, payload, 0, payload.size)
            (arguments[3] as Memory).setInt(0, payload.size)
            1
        }

        val readMemory = Memory(8)
        assertEquals(2, host.read(pipe, readMemory, 8))
        assertArrayEquals(byteArrayOf(0x11, 0x22), readMemory.getByteArray(0, 2))

        native.onKernelInt = { name, arguments ->
            assertEquals("WriteFile", name)
            assertEquals(3, arguments[2])
            (arguments[3] as Memory).setInt(0, 3)
            1
        }
        val writeMemory = Memory(3).also { it.write(0, byteArrayOf(7, 8, 9), 0, 3) }
        assertEquals(3, host.write(pipe, writeMemory, 3))

        native.onKernelInt = { _, _ -> 0 }
        val writeFailure = assertThrows(IllegalStateException::class.java) {
            host.write(pipe, writeMemory, 3)
        }
        assertTrue(writeFailure.message.orEmpty().contains("Named-pipe write failed"))
    }

    @Test
    fun `pipe read maps closed handles and preserves unexpected win32 failure`() {
        val native = FakeNativeCalls().apply {
            onKernelInt = { _, _ -> 0 }
            errorCode = ERROR_BROKEN_PIPE
        }
        val host = WindowsNetworkServiceHost.WinApi(native)
        assertEquals(0, host.read(pipe, Memory(4), 4))

        native.errorCode = ERROR_ACCESS_DENIED
        val failure = assertThrows(IllegalStateException::class.java) {
            host.read(pipe, Memory(4), 4)
        }
        assertTrue(failure.message.orEmpty().contains("Win32 error $ERROR_ACCESS_DENIED"))
    }

    @Test
    fun `named pipe client process id reports success and native error code`() {
        val native = FakeNativeCalls().apply {
            onKernelInt = { name, arguments ->
                assertEquals("GetNamedPipeClientProcessId", name)
                (arguments[1] as Memory).setInt(0, 4321)
                1
            }
        }
        val host = WindowsNetworkServiceHost.WinApi(native)
        assertEquals(4321, host.namedPipeClientProcessId(pipe))

        native.onKernelInt = { _, _ -> 0 }
        native.errorCode = ERROR_ACCESS_DENIED
        val failure = assertThrows(IllegalStateException::class.java) {
            host.namedPipeClientProcessId(pipe)
        }
        assertTrue(failure.message.orEmpty().contains("named-pipe-client-process-id"))
        assertTrue(failure.message.orEmpty().contains("Win32 error $ERROR_ACCESS_DENIED"))
    }

    private class FakeNativeCalls : WindowsNetworkServiceNativeCalls {
        var errorCode = 0
        var kernelIntCalls = 0
        var advapiIntCalls = 0
        var onKernelInt: (String, Array<out Any?>) -> Int = { _, _ -> error("Unexpected kernel32 call") }
        var onAdvapiInt: (String, Array<out Any?>) -> Int = { _, _ -> error("Unexpected advapi32 call") }
        var onAdvapiPointer: (String, Array<out Any?>) -> Pointer? = { _, _ -> error("Unexpected pointer call") }
        var onLastError: () -> Int = { errorCode }

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int {
            kernelIntCalls++
            return onKernelInt(name, arguments)
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int {
            advapiIntCalls++
            return onAdvapiInt(name, arguments)
        }

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? =
            error("Unexpected kernel32 pointer call: $name")

        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? =
            onAdvapiPointer(name, arguments)

        override fun wtsInt(name: String, arguments: Array<out Any?>): Int =
            error("Unexpected WTS call: $name")

        override fun lastError(): Int = onLastError()
    }

    private companion object {
        val pipe = Pointer(0x5678L)
        const val ERROR_PIPE_CONNECTED = 535
        const val ERROR_PIPE_LISTENING = 536
        const val ERROR_BROKEN_PIPE = 109
        const val ERROR_ACCESS_DENIED = 5
    }
}
