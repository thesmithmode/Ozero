package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class WindowsServiceNativePipeSessionTest {
    @TempDir
    lateinit var root: Path

    private val request = WindowsNetworkBrokerProtocol.Request.Start(
        UUID(1, 2),
        UUID(3, 4),
        RoutePlan(
            interfaceName = "ozero",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        ),
    )
    private val events = mutableListOf<String>()
    private val native = ServerCalls()
    private val host = WindowsNetworkServiceHost.WinApi(native, programFiles = { "C:/Program Files" })

    private fun serve() {
        val journal = WindowsNetworkServiceJournal(root)
        val routes = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                assertEquals(request.plan, plan)
                assertTrue(Files.exists(root.resolve("network-lease.bin")))
                events += "activate"
                return AutoCloseable { events += "rollback" }
            }
        }
        host.serveOnePipe(WindowsNetworkLeaseService(routes, journal), journal)
    }

    @Test
    fun `native framing authenticates before mutation and EOF rolls back before disconnect`() {
        serve()
        assertEquals(
            listOf(
                "descriptor", "create", "free-descriptor", "connect", "impersonate", "revert",
                "activate", "flush", "rollback", "disconnect", "close",
            ),
            events,
        )
        val input = DataInputStream(native.output.toByteArray().inputStream())
        val response = WindowsNetworkBrokerProtocol.decodeResponse(WindowsNetworkBrokerProtocol.readFrame(input))
        assertEquals(WindowsNetworkBrokerProtocol.Response(request.requestId, true), response)
        assertEquals(0, input.available())
        assertFalse(Files.exists(root.resolve("network-lease.bin")))
    }

    @Test
    fun `descriptor failure cannot create a pipe with fallback permissions`() {
        native.descriptorSuccess = false
        val failure = assertThrows(IllegalStateException::class.java) { serve() }
        assertTrue(failure.message.orEmpty().contains("security descriptor"))
        assertEquals(listOf("descriptor"), events)
    }

    @Test
    fun `failed connection and concurrent shutdown both close without reading a request`() {
        for (connected in listOf(false, true)) {
            events.clear()
            native.connect = {
                if (connected) host.requestStop()
                if (connected) 1 else 0
            }
            serve()
            assertEquals(listOf("descriptor", "create", "free-descriptor", "connect", "disconnect", "close"), events)
            assertEquals(0, native.readCount)
        }
    }

    @Test
    fun `different console session and zero process handle fail closed after impersonation`() {
        native.session = 8
        val wrongSession = assertThrows(IllegalArgumentException::class.java) { serve() }
        assertTrue(wrongSession.message.orEmpty().contains("active local user session"))
        assertEquals(listOf("impersonate", "revert", "disconnect", "close"), events.takeLast(4))

        events.clear()
        native.resetInput()
        native.session = 7
        native.process = Pointer(0)
        val noProcess = assertThrows(IllegalStateException::class.java) { serve() }
        assertTrue(noProcess.message.orEmpty().contains("open-caller-process"))
        assertEquals(listOf("impersonate", "revert", "disconnect", "close"), events.takeLast(4))
        assertEquals(0, native.output.size())
        assertFalse(Files.exists(root.resolve("network-lease.bin")))
    }

    private inner class ServerCalls : WindowsNetworkServiceNativeCalls {
        private val pipe = Pointer(17)
        private val token = Pointer(18)
        private val descriptor = Pointer(19)
        private val sid = Memory(128).apply { setWideString(0, "S-1-5-21-1") }
        private val frame = ByteArrayOutputStream().also {
            WindowsNetworkBrokerProtocol.writeFrame(DataOutputStream(it), WindowsNetworkBrokerProtocol.encode(request))
        }.toByteArray()
        private val input = frame.inputStream()
        val output = ByteArrayOutputStream()
        var session = 7
        var process = Pointer(20)
        var descriptorSuccess = true
        var connect = { 1 }
        var readCount = 0

        fun resetInput() = input.reset()

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int {
            when (name) {
                "WTSGetActiveConsoleSessionId" -> return 7
                "ConnectNamedPipe" -> {
                    events += "connect"
                    return connect()
                }
                "GetNamedPipeClientProcessId" -> (arguments[1] as Memory).setInt(0, 42)
                "SetNamedPipeHandleState" -> assertEquals(0, (arguments[1] as Memory).getInt(0))
                "ProcessIdToSessionId" -> (arguments[1] as Memory).setInt(0, session)
                "GetProcessTimes" -> (arguments[1] as Memory).setLong(0, 123456L)
                "QueryFullProcessImageNameW" -> {
                    (arguments[2] as Memory).setWideString(0, "C:/Program Files/Ozero/Ozero.exe")
                }
                "ReadFile" -> {
                    readCount++
                    val bytes = input.readNBytes(minOf(arguments[2] as Int, 5))
                    (arguments[1] as Memory).write(0, bytes, 0, bytes.size)
                    (arguments[3] as Memory).setInt(0, bytes.size)
                }
                "WriteFile" -> {
                    val size = minOf(arguments[2] as Int, 5)
                    output.write((arguments[1] as Memory).getByteArray(0, size))
                    (arguments[3] as Memory).setInt(0, size)
                }
                "FlushFileBuffers" -> events += "flush"
                "DisconnectNamedPipe" -> events += "disconnect"
                "CloseHandle" -> if (arguments.first() == pipe) events += "close"
                else -> error("Unexpected call $name")
            }
            return 1
        }

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? = when (name) {
            "CreateNamedPipeW" -> {
                events += "create"
                assertEquals(listOf(3, 9, 1), arguments.slice(1..3))
                val attributes = arguments.last() as Memory
                val width = Native.POINTER_SIZE.toLong()
                assertEquals(width * 3, attributes.size())
                assertEquals(attributes.size().toInt(), attributes.getInt(0))
                assertEquals(descriptor, attributes.getPointer(width))
                assertEquals(0, attributes.getInt(width * 2))
                pipe
            }
            "LocalFree" -> {
                if (arguments.first() == descriptor) events += "free-descriptor"
                null
            }
            "GetCurrentThread" -> Pointer(21)
            "OpenProcess" -> process
            else -> error("Unexpected call $name")
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int {
            when (name) {
                "GetTokenInformation" -> {
                    val data = arguments[2] as Memory
                    if (arguments[1] == 1) data.setPointer(0, sid) else data.setInt(0, session)
                }
                "ConvertSidToStringSidW", "ConvertStringSidToSidW" -> (arguments[1] as Memory).setPointer(0, sid)
                "ConvertStringSecurityDescriptorToSecurityDescriptorW" -> {
                    events += "descriptor"
                    val sddl = (arguments[0] as Memory).getWideString(0)
                    assertEquals("D:P(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;S-1-5-21-1)", sddl)
                    if (!descriptorSuccess) return 0
                    (arguments[2] as Memory).setPointer(0, descriptor)
                }
                "ImpersonateNamedPipeClient" -> events += "impersonate"
                "OpenThreadToken" -> (arguments[3] as Memory).setPointer(0, token)
                "CheckTokenMembership" -> (arguments[2] as Memory).setInt(0, 1)
                "RevertToSelf" -> events += "revert"
                else -> error("Unexpected call $name")
            }
            return 1
        }

        override fun wtsInt(name: String, arguments: Array<out Any?>): Int {
            assertEquals("WTSQueryUserToken", name)
            (arguments.last() as Memory).setPointer(0, token)
            return 1
        }
        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? = error("Unexpected call $name")
        override fun lastError() = 5
    }
}
