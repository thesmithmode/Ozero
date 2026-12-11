package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.WString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
        override fun createFile(name: WString, access: Int, share: Int, security: Pointer?, creation: Int,
                                flags: Int, template: Pointer?) = created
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
        override fun closeServiceHandle(handle: Pointer) { closed += Pointer.nativeValue(handle) }
        override fun close(handle: Pointer) { closed += Pointer.nativeValue(handle) }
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

        val createFailed = FakeNative().apply { created = Pointer(-1) }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(createFailed, requireWindows = false)
        }
        assertTrue(createFailed.closed.isEmpty())
    }
}
