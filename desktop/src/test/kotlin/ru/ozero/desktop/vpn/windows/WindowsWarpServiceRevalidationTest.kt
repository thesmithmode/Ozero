package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpServiceRevalidationTest {
    private val executable = Path.of("/ProgramData/Ozero/WarpRuntime/ozero123456789/amneziawg.exe")
    private val inspector = WindowsAmneziaWarpServiceProcessInspector

    @Test
    fun `every failed capture releases exactly the resources acquired before that step`() {
        val expected = listOf(
            emptyList(),
            listOf(1L),
            listOf(2L, 1L),
            listOf(2L, 1L),
            listOf(2L, 1L),
            listOf(3L, 2L, 1L),
            listOf(3L, 2L, 1L),
            listOf(3L, 2L, 1L),
        )
        expected.forEachIndexed { index, closed ->
            for (failure in listOf(IOException("SCM read"), CancellationException("shutdown"))) {
                val calls = Calls(executable) { step -> if (step == index) throw failure }
                val actual = assertThrows(failure.javaClass) {
                    inspector.captureOwnedServiceProcess(SERVICE, executable, calls, pipePid = 321)
                }
                assertSame(failure, actual)
                assertEquals(closed, calls.closed, "Capture step $index")
            }
        }
    }

    @Test
    fun `successful revalidation transfers only the process and waits against one shared deadline`() {
        val calls = Calls(executable) {}
        val owned = checkNotNull(inspector.captureOwnedServiceProcess(SERVICE, executable, calls))
        owned.use {
            assertEquals(listOf(2L, 1L), calls.closed)
            val clock = ArrayDeque(listOf(0L, 1_500_000L, 8_000_000L))
            val second = Calls(executable) {}
            val process = checkNotNull(inspector.captureOwnedServiceProcess(SERVICE, executable, second, 321))
            process.use {
                assertTrue(WindowsAmneziaWarpProcessWait.awaitAll(listOf(owned, process), 8) { clock.removeFirst() })
                assertEquals(listOf(6), calls.waits)
                assertEquals(listOf(0), second.waits)
            }
            assertEquals(listOf(2L, 1L, 3L), second.closed)
            assertEquals(listOf(2L, 1L), calls.closed)
        }
        assertEquals(listOf(2L, 1L, 3L), calls.closed)
    }

    private class Calls(
        private val executable: Path,
        private val checkpoint: (Int) -> Unit,
    ) : WindowsAmneziaWarpServiceProcessInspector.NativeCalls {
        private var step = 0
        val closed = mutableListOf<Long>()
        val waits = mutableListOf<Int>()

        override fun openManager(): Pointer {
            checkpoint(step++)
            return Pointer(1)
        }

        override fun openService(manager: Pointer?, name: String): Pointer {
            assertEquals(Pointer(1), manager)
            assertEquals(SERVICE, name)
            checkpoint(step++)
            return Pointer(2)
        }

        override fun queryBinaryPath(service: Pointer?): String {
            assertEquals(Pointer(2), service)
            checkpoint(step++)
            return "\"$executable\" /service"
        }

        override fun queryStatus(service: Pointer?): WindowsAmneziaWarpServiceStatus {
            assertEquals(Pointer(2), service)
            checkpoint(step++)
            return WindowsAmneziaWarpServiceStatus().apply {
                currentState = 4
                processId = 321
            }
        }

        override fun openProcess(processId: Int): Pointer {
            assertEquals(321, processId)
            checkpoint(step++)
            return Pointer(3)
        }

        override fun createProcessHandle(handle: Pointer): WindowsAmneziaWarpCapturedProcessHandle {
            assertEquals(Pointer(3), handle)
            checkpoint(step++)
            return object : WindowsAmneziaWarpCapturedProcessHandle {
                override fun awaitExit(timeoutMillis: Int): Boolean {
                    waits += timeoutMillis
                    return true
                }

                override fun close() = closeProcessHandle(handle)
            }
        }

        override fun closeProcessHandle(handle: Pointer) {
            assertEquals(Pointer(3), handle)
            closed += Pointer.nativeValue(handle)
        }

        override fun closeServiceHandle(handle: Pointer) {
            assertTrue(handle == Pointer(1) || handle == Pointer(2))
            closed += Pointer.nativeValue(handle)
        }

        override fun lastError(): Int = error("Unexpected invalid handle")
    }

    private companion object {
        const val SERVICE = "AmneziaWGTunnel\$ozero123456789"
    }
}
