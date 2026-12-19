package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class WindowsAmneziaWarpOwnershipBoundaryTest {
    private val tunnel = "ozero123456789"
    private val inspector = WindowsAmneziaWarpServiceProcessInspector
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `pipe ownership rejects malformed tunnel names before querying service paths`() {
        for (invalid in listOf("ozero", "../$tunnel", "ozero12345678!", "OZERO123456789")) {
            assertThrows(IllegalArgumentException::class.java) { inspector.ownsPipe(invalid, 42) }
        }
    }

    @Test
    fun `recovery rejects paths outside the fixed runtime before querying service aliases`(@TempDir root: Path) {
        val operations = WindowsWarpRecoveryOperations(
            query = { error("Unexpected service lookup") },
            prepareDirectory = { error("Unexpected directory preparation") },
            capture = { _, _ -> error("Unexpected process capture") },
            uninstall = { _, _ -> error("Unexpected uninstall") },
            deleteRuntime = { error("Unexpected deletion") },
        )
        for (path in listOf("../$tunnel", "nested/$tunnel", ".")) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                provider.recoverRuntime(path, root, operations)
            }
            assertEquals("The Windows WARP runtime escaped its fixed service directory.", failure.message)
        }
    }

    @Test
    fun `tree cleanup fails closed if the supplied directory does not match the normalized path`(@TempDir root: Path) {
        val directory = Files.createDirectory(root.resolve(tunnel))
        val marker = Files.writeString(directory.resolve("wintun.dll"), "retained")
        val cleaner = WindowsWarpRuntimeTreeCleaner(
            runtimeRoot = root,
            tunnelDirectory = root.resolve(".").resolve(tunnel),
            assertTunnelUnregistered = {},
            requireSecureDirectory = { error("Unexpected native validation") },
            inspectOverride = { error("Unexpected inspection") },
            deleteOverride = { _, _ -> error("Unexpected deletion") },
        )
        val failure = assertThrows(IllegalArgumentException::class.java) { cleaner.delete() }
        assertEquals("The Windows WARP cleanup path escaped its service directory.", failure.message)
        assertEquals("retained", Files.readString(marker))
    }

    @Test
    fun `service binary lookup closes only real handles when SCM returns zero pointers`() {
        val name = WindowsAmneziaWarpServiceIdentity.names(tunnel).first()
        for (manager in listOf(Pointer(0), Pointer(1))) {
            val calls = ServiceCalls(manager, Pointer(0))
            assertThrows(IOException::class.java) { inspector.queryWindowsServiceBinaryPath(name, calls) }
            val expected = if (Pointer.nativeValue(manager) == 0L) emptyList() else listOf(1L)
            assertEquals(expected, calls.closed)
        }
    }

    @Test
    fun `process revalidation failure releases each acquired handle once in reverse order`() {
        val name = WindowsAmneziaWarpServiceIdentity.names(tunnel).first()
        for (failurePoint in listOf("binary", "status", "transfer")) {
            val calls = ServiceCalls(Pointer(1), Pointer(2), failurePoint)
            val failure = assertThrows(IOException::class.java) {
                inspector.captureOwnedServiceProcess(name, calls.executable, calls, pipePid = 42)
            }
            assertEquals(failurePoint, failure.message)
            assertEquals(listOf(3L, 2L, 1L), calls.closed)
            assertTrue(calls.opened)
        }
    }

    @Test
    fun `invalid process handles are never closed and a stopped process is released immediately`() {
        val name = WindowsAmneziaWarpServiceIdentity.names(tunnel).first()
        val invalid = ServiceCalls(Pointer(1), Pointer(2), "zero")
        val failure = assertThrows(IllegalStateException::class.java) {
            inspector.captureOwnedServiceProcess(name, invalid.executable, invalid)
        }
        assertTrue(failure.message.orEmpty().contains("Win32 error 5"))
        assertEquals(listOf(2L, 1L), invalid.closed)

        val stopped = ServiceCalls(Pointer(1), Pointer(2), "stopped")
        assertNull(inspector.captureOwnedServiceProcess(name, stopped.executable, stopped))
        assertEquals(listOf(3L, 2L, 1L), stopped.closed)
    }

    private class ServiceCalls(
        private val manager: Pointer,
        private val service: Pointer,
        private val failurePoint: String = "",
    ) : WindowsAmneziaWarpServiceProcessInspector.NativeCalls {
        val executable = Path.of("WarpRuntime", "ozero123456789", "amneziawg.exe")
        val closed = mutableListOf<Long>()
        var opened = false
        override fun openManager() = manager
        override fun openService(manager: Pointer?, name: String) = service
        override fun lastError() = 5
        override fun closeServiceHandle(handle: Pointer) {
            closed += Pointer.nativeValue(handle)
        }
        override fun closeProcessHandle(handle: Pointer) {
            closed += Pointer.nativeValue(handle)
        }
        override fun queryBinaryPath(service: Pointer?): String {
            if (opened && failurePoint == "binary") throw IOException("binary")
            return "\"$executable\" /service"
        }
        override fun queryStatus(service: Pointer?): WindowsAmneziaWarpServiceStatus {
            if (opened && failurePoint == "status") throw IOException("status")
            return WindowsAmneziaWarpServiceStatus().apply {
                currentState = if (opened && failurePoint == "stopped") 1 else 4
                processId = if (currentState == 1) 0 else 42
            }
        }
        override fun openProcess(processId: Int): Pointer {
            assertEquals(42, processId)
            opened = true
            return if (failurePoint == "zero") Pointer(0) else Pointer(3)
        }
        override fun createProcessHandle(handle: Pointer): WindowsAmneziaWarpCapturedProcessHandle {
            assertEquals("transfer", failurePoint)
            throw IOException("transfer")
        }
    }
}
