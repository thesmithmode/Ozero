package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException

class WindowsAmneziaWarpServiceProcessInspectorNativeMatrixTest {
    private val serviceName = "AmneziaWGTunnel\$ozero123456789"
    private val executable = Path.of("/ProgramData/Ozero/WarpRuntime/ozero123456789/amneziawg.exe")
    private val command = "\"$executable\" /service"

    @Test
    fun `different pipe owner is rejected before opening service process`() {
        val calls = Calls().apply {
            binaryPaths += command
            statuses += status(4, 321)
        }

        val handle = WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(
            serviceName, executable, calls, pipePid = 322,
        )

        assertNull(handle)
        assertEquals(listOf("service", "manager"), calls.closedServiceHandles)
        assertTrue(calls.closedProcessHandles.isEmpty())
    }

    @Test
    fun `service binary query covers SCM handles config failures and cleanup`() {
        val success = Calls().apply { binaryPaths += command }
        assertEquals(
            command,
            WindowsAmneziaWarpServiceProcessInspector.queryWindowsServiceBinaryPath(serviceName, success),
        )
        assertEquals(listOf("service", "manager"), success.closedServiceHandles)

        val missing = Calls().apply {
            serviceHandle = null
            error = 1060
        }
        assertNull(WindowsAmneziaWarpServiceProcessInspector.queryWindowsServiceBinaryPath(serviceName, missing))
        assertEquals(listOf("manager"), missing.closedServiceHandles)

        val managerFailure = Calls().apply { managerHandle = null }
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.queryWindowsServiceBinaryPath(serviceName, managerFailure)
        }
        assertTrue(managerFailure.closedServiceHandles.isEmpty())

        val serviceFailure = Calls().apply {
            serviceHandle = null
            error = 5
        }
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.queryWindowsServiceBinaryPath(serviceName, serviceFailure)
        }
        assertEquals(listOf("manager"), serviceFailure.closedServiceHandles)

        val configFailure = Calls().apply { binaryFailure = IOException("config") }
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.queryWindowsServiceBinaryPath(serviceName, configFailure)
        }
        assertEquals(listOf("service", "manager"), configFailure.closedServiceHandles)
    }

    @Test
    fun `process capture covers ownership status races process failures and all handle cleanup`() {
        verifyInitialCaptureStates()
        verifyProcessOpenFailures()
        verifyCaptureRaces()
    }

    private fun verifyInitialCaptureStates() {
        val success = Calls().apply {
            binaryPaths += command
            binaryPaths += command
            statuses += status(4, 321)
            statuses += status(4, 321)
        }
        assertNotNull(
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(serviceName, executable, success),
        )
        assertEquals(listOf("service", "manager"), success.closedServiceHandles)
        assertTrue(success.closedProcessHandles.isEmpty())

        val absent = Calls().apply {
            serviceHandle = null
            error = 1060
        }
        assertNull(
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(serviceName, executable, absent),
        )
        assertEquals(listOf("manager"), absent.closedServiceHandles)

        val unowned = Calls().apply { binaryPaths += "\"/ProgramData/other.exe\" /service" }
        assertThrows(IllegalStateException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(serviceName, executable, unowned)
        }
        assertEquals(listOf("service", "manager"), unowned.closedServiceHandles)

        val stopped = Calls().apply {
            binaryPaths += command
            statuses += status(1, 0)
        }
        assertNull(
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(serviceName, executable, stopped),
        )
        assertEquals(listOf("service", "manager"), stopped.closedServiceHandles)

        val ambiguous = Calls().apply {
            binaryPaths += command
            statuses += status(4, 0)
        }
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(serviceName, executable, ambiguous)
        }
        assertEquals(listOf("service", "manager"), ambiguous.closedServiceHandles)
    }

    private fun verifyProcessOpenFailures() {
        val processOpenFailureStopped = Calls().apply {
            binaryPaths += command
            statuses += status(4, 654)
            statuses += status(1, 0)
            processHandle = null
            error = 5
        }
        assertNull(
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(
                serviceName,
                executable,
                processOpenFailureStopped,
            ),
        )
        assertEquals(listOf("service", "manager"), processOpenFailureStopped.closedServiceHandles)

        val processOpenFailureStillRunning = Calls().apply {
            binaryPaths += command
            statuses += status(4, 654)
            statuses += status(4, 654)
            processHandle = null
            error = 5
        }
        assertThrows(IllegalStateException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(
                serviceName,
                executable,
                processOpenFailureStillRunning,
            )
        }
        assertEquals(listOf("service", "manager"), processOpenFailureStillRunning.closedServiceHandles)
    }

    private fun verifyCaptureRaces() {
        val changedBinary = Calls().apply {
            binaryPaths += command
            statuses += status(4, 777)
            binaryPaths += "\"/ProgramData/other.exe\" /service"
        }
        assertThrows(IllegalStateException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(serviceName, executable, changedBinary)
        }
        assertEquals(listOf("service", "manager"), changedBinary.closedServiceHandles)
        assertEquals(listOf("process"), changedBinary.closedProcessHandles)

        val changedProcess = Calls().apply {
            binaryPaths += command
            binaryPaths += command
            statuses += status(4, 777)
            statuses += status(4, 778)
        }
        assertThrows(IllegalStateException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(
                serviceName,
                executable,
                changedProcess,
            )
        }
        assertEquals(listOf("process"), changedProcess.closedProcessHandles)
        assertEquals(listOf("service", "manager"), changedProcess.closedServiceHandles)

        val statusFailure = Calls().apply {
            binaryPaths += command
            statusFailure = IOException("status")
        }
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(serviceName, executable, statusFailure)
        }
        assertEquals(listOf("service", "manager"), statusFailure.closedServiceHandles)
    }

    @Test
    fun `invalid handles are never released even after a failed process lookup`() {
        val inspector = WindowsAmneziaWarpServiceProcessInspector
        val noManager = Calls().apply { managerHandle = Pointer(0) }
        assertThrows(IOException::class.java) {
            inspector.captureOwnedServiceProcess(serviceName, executable, noManager)
        }
        assertTrue(noManager.closedServiceHandles.isEmpty())
        val noService = Calls().apply {
            serviceHandle = Pointer(0)
            error = 5
        }
        assertThrows(IOException::class.java) {
            inspector.captureOwnedServiceProcess(serviceName, executable, noService)
        }
        assertEquals(listOf("manager"), noService.closedServiceHandles)
        val noProcess = Calls().apply {
            binaryPaths += command
            statuses += status(4, 321)
            statuses += status(1, 0)
            processHandle = Pointer(0)
        }
        assertNull(inspector.captureOwnedServiceProcess(serviceName, executable, noProcess, 321))
        assertTrue(noProcess.closedProcessHandles.isEmpty())
        assertEquals(listOf("service", "manager"), noProcess.closedServiceHandles)
    }

    @Test
    fun `capture releases the process exactly once if it stops or ownership transfer is cancelled`() {
        for (stopped in listOf(true, false)) {
            val calls = Calls().apply {
                binaryPaths += command
                binaryPaths += command
                statuses += status(4, 321)
                statuses += if (stopped) status(1, 0) else status(4, 321)
                cancelTransfer = true
            }
            fun capture() = WindowsAmneziaWarpServiceProcessInspector.captureOwnedServiceProcess(
                serviceName, executable, calls, pipePid = 321,
            )
            if (stopped) {
                assertNull(capture())
            } else {
                assertThrows(CancellationException::class.java) { capture() }
            }
            assertEquals(listOf("process"), calls.closedProcessHandles)
            assertEquals(listOf("service", "manager"), calls.closedServiceHandles)
        }
    }

    private fun status(state: Int, processId: Int) = WindowsAmneziaWarpServiceStatus().apply {
        currentState = state
        this.processId = processId
    }

    private class Calls : WindowsAmneziaWarpServiceProcessInspector.NativeCalls {
        var managerHandle: Pointer? = Pointer(1)
        var serviceHandle: Pointer? = Pointer(2)
        var processHandle: Pointer? = Pointer(3)
        var error: Int = 0
        var binaryFailure: IOException? = null
        var statusFailure: IOException? = null
        val binaryPaths = ArrayDeque<String>()
        val statuses = ArrayDeque<WindowsAmneziaWarpServiceStatus>()
        val closedServiceHandles = mutableListOf<String>()
        val closedProcessHandles = mutableListOf<String>()

        override fun openManager(): Pointer? = managerHandle
        override fun openService(manager: Pointer?, name: String): Pointer? = serviceHandle
        override fun queryBinaryPath(service: Pointer?): String {
            binaryFailure?.let { throw it }
            return binaryPaths.removeFirst()
        }
        override fun queryStatus(service: Pointer?): WindowsAmneziaWarpServiceStatus {
            statusFailure?.let { throw it }
            return statuses.removeFirst()
        }
        override fun openProcess(processId: Int): Pointer? = processHandle
        override fun lastError(): Int = error
        var cancelTransfer = false
        override fun createProcessHandle(handle: Pointer): WindowsAmneziaWarpCapturedProcessHandle {
            if (cancelTransfer) throw CancellationException("capture cancelled")
            return FakeCapturedProcessHandle()
        }
        override fun closeServiceHandle(handle: Pointer) {
            closedServiceHandles += if (Pointer.nativeValue(handle) == 2L) "service" else "manager"
        }
        override fun closeProcessHandle(handle: Pointer) {
            closedProcessHandles += "process"
        }
    }

    private class FakeCapturedProcessHandle : WindowsAmneziaWarpCapturedProcessHandle {
        override fun awaitExit(timeoutMillis: Int): Boolean = true
        override fun close() = Unit
    }
}
