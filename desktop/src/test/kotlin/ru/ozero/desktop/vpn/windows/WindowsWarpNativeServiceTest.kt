package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path

class WindowsWarpNativeServiceTest {
    private val api = FakeWindowsLibrary()
    private val service = Pointer(23)
    private val inspector = WindowsAmneziaWarpServiceProcessInspector

    @Test
    fun `configuration sizing rejects negative empty and oversized results before reading`() {
        for (size in listOf(-1, 0, 65537)) {
            api.calls.clear()
            api.onInt = { _, args ->
                assertEquals(listOf(service, null, 0), args.take(3))
                (args[3] as Memory).setInt(0, size)
                0
            }
            val failure = assertThrows(IOException::class.java) { inspector.readServiceBinaryPath(service, api) }
            assertTrue(failure.message.orEmpty().contains("size is invalid"))
            assertEquals(listOf("QueryServiceConfigW"), api.calls)
        }
    }

    @Test
    fun `configuration reads the returned wide string and rejects absent path or failed second call`() {
        val path = Memory(256).apply { setWideString(0, "C:\\WarpRuntime\\amneziawg.exe") }
        for (case in listOf("success", "missing", "failure")) {
            api.calls.clear()
            api.onInt = { _, args ->
                assertEquals(service, args[0])
                if (args[1] == null) {
                    (args[3] as Memory).setInt(0, 65536)
                    0
                } else {
                    val memory = args[1] as Memory
                    assertEquals(65536L, memory.size())
                    assertEquals(65536, args[2])
                    WindowsAmneziaWarpServiceConfig(memory).apply {
                        binaryPath = if (case == "missing") null else path
                        write()
                    }
                    if (case == "failure") 0 else 1
                }
            }
            when (case) {
                "success" -> assertEquals(path.getWideString(0), inspector.readServiceBinaryPath(service, api))
                "missing" -> assertThrows(IOException::class.java) { inspector.readServiceBinaryPath(service, api) }
                else -> assertThrows(IllegalStateException::class.java) {
                    inspector.readServiceBinaryPath(service, api)
                }
            }
            assertEquals(List(2) { "QueryServiceConfigW" }, api.calls)
        }
    }

    @Test
    fun `process status is consumed only on successful SCM return`() {
        for (result in listOf(0, 1)) {
            api.onInt = { name, args ->
                assertEquals("QueryServiceStatusEx", name)
                assertEquals(listOf(service, 0), args.take(2))
                val status = WindowsAmneziaWarpServiceStatus().apply {
                    currentState = 4
                    processId = 987
                    write()
                }
                assertEquals(status.size(), args[3])
                (args[2] as Pointer).write(0, status.pointer.getByteArray(0, status.size()), 0, status.size())
                result
            }
            if (result == 0) {
                assertThrows(IllegalStateException::class.java) { inspector.readServiceStatus(service, api) }
            } else {
                val status = inspector.readServiceStatus(service, api)
                assertEquals(4, status.currentState)
                assertEquals(987, status.processId)
            }
        }
    }

    @Test
    fun `pipe owner requires a matching live process and checks both service aliases when needed`() {
        val tunnel = "ozero123456789"
        val root = Path.of("WarpRuntime")
        val aliases = WindowsAmneziaWarpServiceIdentity.names(tunnel)
        for ((pid, waits, accepted) in listOf(
            Triple(99, emptyList(), false),
            Triple(42, listOf(0, 0), false),
            Triple(42, listOf(258), true),
            Triple(42, listOf(0, 258), true),
        )) {
            val services = mutableListOf<String>()
            val results = ArrayDeque(waits)
            api.calls.clear()
            api.onInt = { name, args ->
                assertEquals(Pointer(3), args.first())
                when (name) {
                    "WaitForSingleObject" -> {
                        assertEquals(0, args.last())
                        results.removeFirst()
                    }
                    "CloseHandle" -> 1
                    else -> error("Unexpected call")
                }
            }
            val calls = object : WindowsAmneziaWarpServiceProcessInspector.NativeCalls {
                override fun openManager() = Pointer(1)
                override fun openService(manager: Pointer?, name: String): Pointer {
                    services += name
                    return service
                }
                override fun queryBinaryPath(service: Pointer?) =
                    "\"${root.resolve(tunnel).resolve("amneziawg.exe")}\" /service"
                override fun queryStatus(service: Pointer?) = WindowsAmneziaWarpServiceStatus().apply {
                    currentState = 4
                    processId = 42
                }
                override fun openProcess(processId: Int) = Pointer(3)
                override fun lastError() = error("Unexpected error")
                override fun closeServiceHandle(handle: Pointer) = Unit
                override fun closeProcessHandle(handle: Pointer) = error("Ownership already transferred")
                override fun createProcessHandle(handle: Pointer) = WindowsAmneziaWarpProcessHandle(handle, api)
            }

            assertEquals(accepted, inspector.ownsRuntimePipe(tunnel, pid, root, calls))
            assertEquals(aliases.take(if (waits.size == 1) 1 else 2), services)
            assertEquals(waits.flatMap { listOf("WaitForSingleObject", "CloseHandle") }, api.calls)
        }
    }

    @Test
    fun `wait failure never indicates exit and repeated close releases exactly one handle`() {
        api.onInt = { name, _ -> if (name == "WaitForSingleObject") -1 else 1 }
        val process = WindowsAmneziaWarpProcessHandle(Pointer(9), api)
        assertThrows(IOException::class.java) { process.awaitExit(100) }
        assertFalse(api.calls.contains("CloseHandle"))
        process.close()
        process.close()
        assertEquals(listOf("WaitForSingleObject", "CloseHandle"), api.calls)
    }
}
