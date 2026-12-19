package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.WString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Request
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Response
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.util.UUID

/** Exercises pipe/SCM trust decisions through the injected boundary; no Windows library is loaded. */
class WindowsNetworkBrokerNativeSeamTest {
    private open class FakeNative : WindowsNetworkBrokerClient.Api() {
        val pipe = Pointer(0x11)
        val manager = Pointer(0x22)
        val service = Pointer(0x33)
        val closed = mutableListOf<Long>()
        var waitResult = 1
        var created: Pointer? = pipe
        var pidResult = Triple(true, 41, 0)
        var managerResult: Pointer? = manager
        var serviceResult: Pointer? = service
        var statusResult = WindowsBrokerServiceStatus().apply {
            processId = 41
            currentState = 4
        }
        var commandResult = "\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service"
        var managerFailure = false
        var serviceFailure = false
        var statusFailure = false
        var commandFailure = false

        override fun waitNamedPipe(name: WString, timeout: Int) = waitResult
        override fun createFile(
            name: WString,
            access: Int,
            share: Int,
            security: Pointer?,
            creation: Int,
            flags: Int,
            template: Pointer?,
        ) = created
        override fun queryPipeServerPid(pipe: Pointer) = pidResult
        override fun openServiceManager(onStage: (String) -> Unit): Pointer? {
            if (managerFailure) error("SCM unavailable")
            return managerResult
        }
        override fun openBrokerService(manager: Pointer?, onStage: (String) -> Unit): Pointer? {
            if (serviceFailure) error("service unavailable")
            return serviceResult
        }
        override fun queryBrokerStatus(service: Pointer?, onStage: (String) -> Unit): WindowsBrokerServiceStatus {
            if (statusFailure) error("status unavailable")
            return statusResult
        }
        override fun queryBrokerCommand(service: Pointer?, onStage: (String) -> Unit): String {
            if (commandFailure) error("config unavailable")
            return commandResult
        }
        override fun expectedBrokerCommand(onStage: (String) -> Unit) =
            "\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service"
        override fun closeServiceHandle(handle: Pointer) {
            closed += Pointer.nativeValue(handle)
        }
        override fun close(handle: Pointer) {
            closed += Pointer.nativeValue(handle)
        }
    }

    @Test
    fun `default platform gate runs before any native pipe operation outside Windows`() {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows", true))
        val stages = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.shared.healthCheck(UUID.randomUUID(), stages::add)
        }
        assertTrue(failure.message.orEmpty().contains("only on Windows"))
        assertEquals(listOf("pipe-open-entered"), stages)
    }

    @Test
    fun `successful connection checks identity and closes pipe on client close`() {
        val native = FakeNative()
        val stages = mutableListOf<String>()
        val connection = WindowsNetworkBrokerClient.PipeConnection.open(native, stages::add, requireWindows = false)
        assertTrue(stages.contains("service-identity-verified"))
        connection.close()
        assertEquals(listOf(0x33L, 0x22L, 0x11L), native.closed)
    }

    @Test
    fun `bad process identity closes opened pipe`() {
        val native = FakeNative().apply { pidResult = Triple(true, 99, 0) }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(native, requireWindows = false)
        }
        assertEquals(listOf(0x33L, 0x22L, 0x11L), native.closed)
    }

    @Test
    fun `SCM failures unwind only handles already acquired`() {
        val managerFailure = FakeNative().apply { managerFailure = true }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(managerFailure, requireWindows = false)
        }
        assertEquals(listOf(0x11L), managerFailure.closed)

        val statusFailure = FakeNative().apply { statusFailure = true }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(statusFailure, requireWindows = false)
        }
        assertEquals(listOf(0x33L, 0x22L, 0x11L), statusFailure.closed)

        val serviceFailure = FakeNative().apply { serviceFailure = true }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(serviceFailure, requireWindows = false)
        }
        assertEquals(listOf(0x22L, 0x11L), serviceFailure.closed)

        val commandFailure = FakeNative().apply { commandFailure = true }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(commandFailure, requireWindows = false)
        }
        assertEquals(listOf(0x33L, 0x22L, 0x11L), commandFailure.closed)
    }

    @Test
    fun `service must be running and use the exact installed image command`() {
        val stopped = FakeNative().apply { statusResult.currentState = 1 }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(stopped, requireWindows = false)
        }

        val wrongImage = FakeNative().apply {
            commandResult = "\"C:\\Temp\\Ozero.exe\" --windows-network-service"
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(wrongImage, requireWindows = false)
        }
    }

    @Test
    fun `pipe wait and handle creation failures never attempt SCM`() {
        val waitFailed = FakeNative().apply { waitResult = 0 }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(waitFailed, requireWindows = false)
        }
        assertTrue(waitFailed.closed.isEmpty())

        for (invalidHandle in listOf(null, Pointer(-1))) {
            val createFailed = FakeNative().apply { created = invalidHandle }
            val stages = mutableListOf<String>()
            val failure = assertThrows(IllegalStateException::class.java) {
                WindowsNetworkBrokerClient.PipeConnection.open(createFailed, stages::add, requireWindows = false)
            }
            assertEquals("Could not connect to installed Ozero network service", failure.message)
            assertTrue(stages.last().startsWith("create-pipe-handle-returned succeeded=false"))
            assertTrue(createFailed.closed.isEmpty())
        }
    }

    private class BufferedPipe(response: Response, limit: Int = Int.MAX_VALUE) : FakeNative() {
        val written = ByteArrayOutputStream()
        var writeLimit = 3
        private val incoming = ByteArrayOutputStream().also {
            WindowsNetworkBrokerProtocol.writeFrame(DataOutputStream(it), WindowsNetworkBrokerProtocol.encode(response))
        }.toByteArray().take(limit).toByteArray().inputStream()

        override fun read(handle: Pointer, memory: Memory, length: Int): Int {
            assertEquals(pipe, handle)
            val bytes = incoming.readNBytes(minOf(length, 2))
            memory.write(0, bytes, 0, bytes.size)
            return bytes.size
        }

        override fun write(handle: Pointer, memory: Memory, length: Int): Int {
            assertEquals(pipe, handle)
            val count = minOf(length, writeLimit)
            written.write(memory.getByteArray(0, count))
            return count
        }

        fun connect() = WindowsNetworkBrokerClient.PipeConnection.open(this, requireWindows = false)
    }

    @Test
    fun `partial pipe transfers preserve wire bytes and report correlation only after decode`() {
        val request = Request.Health(UUID.randomUUID(), UUID.randomUUID())
        val response = Response(request.requestId, true, processExitCode = 255)
        val native = BufferedPipe(response)
        val stages = mutableListOf<String>()
        native.connect().use {
            assertEquals(response, it.exchange(request, stages::add))
        }
        val expected = ByteArrayOutputStream()
        WindowsNetworkBrokerProtocol.writeFrame(
            DataOutputStream(expected),
            WindowsNetworkBrokerProtocol.encode(request),
        )
        assertEquals(expected.toByteArray().toList(), native.written.toByteArray().toList())
        assertEquals(
            listOf(
                "request-write-entered",
                "request-write-complete",
                "response-read-entered",
                "response-decoded",
                "response-correlated",
            ),
            stages,
        )
        assertEquals(listOf(0x33L, 0x22L, 0x11L), native.closed)
    }

    @Test
    fun `only correlated stop rejection returns false while a regular exchange throws`() {
        val stop = Request.Stop(UUID.randomUUID(), UUID.randomUUID())
        val rejection = Response(stop.requestId, false, 7)
        BufferedPipe(rejection).connect().use { assertEquals(false, it.stop(stop)) }
        BufferedPipe(rejection.copy(requestId = UUID.randomUUID())).connect().use {
            assertThrows(IllegalArgumentException::class.java) { it.stop(stop) }
        }
        val stages = mutableListOf<String>()
        BufferedPipe(rejection).connect().use {
            assertThrows(RouteConfigurationException::class.java) { it.exchange(stop, stages::add) }
        }
        assertEquals("response-rejected-code-7", stages.last())
    }

    @Test
    fun `truncation and stalled writes never count as a confirmed stop`() {
        val stop = Request.Stop(UUID.randomUUID(), UUID.randomUUID())
        val response = Response(stop.requestId, true)
        for (limit in listOf(0, 3, 4, 12)) {
            BufferedPipe(response, limit).connect().use {
                assertThrows(EOFException::class.java) { it.stop(stop) }
            }
        }
        val stalled = BufferedPipe(response).apply { writeLimit = 0 }
        stalled.connect().use {
            val failure = assertThrows(IllegalStateException::class.java) { it.stop(stop) }
            assertTrue(failure.message.orEmpty().contains("no progress"))
        }
        assertEquals(0, stalled.written.size())
    }

    @Test
    fun `failed PID lookup and zero service handles never close an invalid handle`() {
        val noPid = FakeNative().apply { pidResult = Triple(false, 0, 5) }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(noPid, requireWindows = false)
        }
        assertEquals(listOf(0x11L), noPid.closed)
        val invalid = FakeNative().apply {
            managerResult = Pointer(0)
            serviceResult = Pointer(0)
            statusFailure = true
        }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(invalid, requireWindows = false)
        }
        assertEquals(listOf(0x11L), invalid.closed)
    }
}
