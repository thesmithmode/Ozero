package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

class WindowsBrokerNativeTransportTest {
    private val request = WindowsNetworkBrokerProtocol.Request.Health(UUID(1, 2), UUID(3, 4))
    private val response = WindowsNetworkBrokerProtocol.Response(request.requestId, true, processExitCode = 17)
    private val pipe = Pointer(1)
    private val manager = Pointer(2)
    private val service = Pointer(3)

    @Test
    fun `control cancellation accepts absent pending I O and packet close checks native result`() {
        val success = ClientCalls()
        val api = WindowsNetworkBrokerClient.Api(success)
        api.cancelControlIo(pipe)
        api.closePacketHandle(pipe)
        assertEquals(listOf(pipe), success.closed)

        val absent = ClientCalls("CancelIoEx").apply { errorCode = 1168 }
        WindowsNetworkBrokerClient.Api(absent).cancelControlIo(pipe)
        val rejected = ClientCalls("CancelIoEx")
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.Api(rejected).cancelControlIo(pipe)
        }
        val closeFailure = ClientCalls("CloseHandle")
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.Api(closeFailure).closePacketHandle(pipe)
        }
        assertTrue(closeFailure.closed.isEmpty())
    }

    @Test
    fun `native client verifies SCM identity before fragmented pipe exchange and releases all handles`() {
        val native = ClientCalls()
        native.open().use { connection ->
            assertEquals(listOf(service, manager), native.closed)
            assertEquals(response, connection.exchange(request, native.stages::add))
            val input = DataInputStream(ByteArrayInputStream(native.written.toByteArray()))
            val frame = WindowsNetworkBrokerProtocol.readFrame(input)
            assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(frame))
            assertEquals(0, input.available())
            val verified = native.stages.indexOf("service-identity-verified")
            assertTrue(verified in 0 until native.stages.indexOf("request-write-entered"))
            assertEquals("response-correlated", native.stages.last())
        }
        assertEquals(listOf(service, manager, pipe), native.closed)
    }

    @Test
    fun `native failures release only acquired handles and never send a frame`() {
        val cases = listOf(
            "WaitNamedPipeW" to emptyList(),
            "CreateFileW" to emptyList(),
            "GetNamedPipeServerProcessId" to listOf(pipe),
            "OpenSCManagerW" to listOf(pipe),
            "OpenServiceW" to listOf(manager, pipe),
            "QueryServiceStatusEx" to listOf(service, manager, pipe),
            "QueryServiceConfigW" to listOf(service, manager, pipe),
            "ProgramFiles" to listOf(service, manager, pipe),
        )
        for ((failure, closed) in cases) {
            for (invalid in listOf(null, Pointer(0))) {
                val native = ClientCalls(failure, invalid)
                assertThrows(IllegalStateException::class.java) { native.open() }
                assertEquals(closed, native.closed, failure)
                assertEquals(0, native.written.size())
                assertFalse("service-identity-verified" in native.stages)
                if (failure != "ProgramFiles") {
                    assertTrue(native.stages.last().endsWith("win32Error=5"), failure)
                }
                if (!failure.startsWith("Open")) break
            }
        }
    }

    @Test
    fun `untrusted service metadata and invalid size probes never reach pipe IO`() {
        for (size in listOf(-1, 0, 65537)) {
            val native = ClientCalls().apply { configBytes = size }
            val failure = assertThrows(IllegalStateException::class.java) { native.open() }
            assertTrue(failure.message.orEmpty().contains("configuration size is invalid"))
            assertEquals(listOf(service, manager, pipe), native.closed)
            assertEquals(1, native.configQueries)
        }
        for (reason in listOf("missing-image", "wrong-image", "wrong-pid", "stopped")) {
            val native = ClientCalls(reason)
            assertThrows(IllegalArgumentException::class.java) { native.open() }
            assertEquals(listOf(service, manager, pipe), native.closed)
            assertEquals(0, native.written.size())
        }
    }

    @Test
    fun `native read and write errors surface before accepting any response`() {
        for (operation in listOf("ReadFile", "WriteFile")) {
            val native = ClientCalls(operation)
            native.open().use { connection ->
                val failure = assertThrows(IllegalStateException::class.java) {
                    connection.exchange(request, native.stages::add)
                }
                val verb = if (operation == "ReadFile") "read" else "write"
                assertEquals("Windows network service pipe $verb failed", failure.message)
                assertFalse("response-decoded" in native.stages)
            }
            assertEquals(listOf(service, manager, pipe), native.closed)
        }
    }

    private inner class ClientCalls(
        private val failure: String = "",
        private val invalid: Pointer? = null,
    ) : WindowsNetworkServiceNativeCalls {
        val stages = mutableListOf<String>()
        val closed = mutableListOf<Pointer>()
        val written = ByteArrayOutputStream()
        var errorCode = 5
        var configBytes = 65536
        var configQueries = 0
        private val image = Memory(512).apply {
            val executable = if (failure == "wrong-image") "Other" else "Ozero"
            setWideString(0, "\"C:\\Program Files\\Ozero\\$executable.exe\" --windows-network-service")
        }
        private val input = ByteArrayOutputStream().also {
            WindowsNetworkBrokerProtocol.writeFrame(DataOutputStream(it), WindowsNetworkBrokerProtocol.encode(response))
        }.toByteArray().inputStream()

        fun open() = WindowsNetworkBrokerClient.PipeConnection.open(
            WindowsNetworkBrokerClient.Api(this) { if (failure == "ProgramFiles") null else "C:/Program Files" },
            stages::add,
            requireWindows = false,
        )

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int {
            if (name == failure) return 0
            when (name) {
                "CancelIoEx" -> assertEquals(pipe, arguments.first())
                "WaitNamedPipeW" -> assertTrue(arguments[0].toString().endsWith("\\pipe\\OzeroNetworkBroker"))
                "GetNamedPipeServerProcessId" -> (arguments[1] as Memory).setInt(0, 42)
                "CloseHandle" -> closed += arguments.first() as Pointer
                "ReadFile", "WriteFile" -> {
                    assertEquals(pipe, arguments.first())
                    assertTrue("service-identity-verified" in stages)
                    val memory = arguments[1] as Memory
                    val length = minOf(3, arguments[2] as Int)
                    val count = if (name == "ReadFile") {
                        val bytes = input.readNBytes(length)
                        memory.write(0, bytes, 0, bytes.size)
                        bytes.size
                    } else {
                        written.write(memory.getByteArray(0, length))
                        length
                    }
                    (arguments[3] as Memory).setInt(0, count)
                }
                else -> error("Unexpected call $name")
            }
            return 1
        }

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? {
            assertEquals("CreateFileW", name)
            assertEquals(listOf(0xc0000000.toInt(), 0, null, 3, 0, null), arguments.drop(1))
            return if (failure == name) null else pipe
        }

        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? {
            if (failure == name) return invalid
            return when (name) {
                "OpenSCManagerW" -> {
                    assertEquals(listOf(null, null, 1), arguments.toList())
                    manager
                }
                "OpenServiceW" -> {
                    assertEquals(manager, arguments.first())
                    assertEquals("OzeroNetworkBroker", arguments[1].toString())
                    assertEquals(5, arguments.last())
                    service
                }
                else -> error("Unexpected call $name")
            }
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int {
            when (name) {
                "CloseServiceHandle" -> closed += arguments.first() as Pointer
                "QueryServiceStatusEx" -> {
                    if (failure == name) return 0
                    assertEquals(service, arguments.first())
                    val status = WindowsBrokerServiceStatus().apply {
                        currentState = if (failure == "stopped") 1 else 4
                        processId = if (failure == "wrong-pid") 43 else 42
                        write()
                    }
                    val bytes = status.pointer.getByteArray(0, status.size())
                    (arguments[2] as Pointer).write(0, bytes, 0, bytes.size)
                }
                "QueryServiceConfigW" -> {
                    configQueries++
                    if (arguments[1] == null) {
                        (arguments.last() as Memory).setInt(0, configBytes)
                        return 0
                    }
                    if (failure == name) return 0
                    assertEquals(configBytes, arguments[2])
                    WindowsBrokerServiceConfig(arguments[1] as Memory).apply {
                        binaryPath = if (failure == "missing-image") null else image
                        write()
                    }
                }
                else -> error("Unexpected call $name")
            }
            return 1
        }

        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error("Unexpected WTS call")
        override fun lastError() = errorCode
    }
}
