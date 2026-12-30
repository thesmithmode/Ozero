package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsGuardNativeCoordinationTest {
    private val kernel = FakeWindowsLibrary()
    private val handle = Pointer(23)
    private val guard = WindowsEgressGuard

    @Test
    fun `missing native libraries preserve the original cause and never publish a lease`() {
        val problem = UnsatisfiedLinkError()
        val semaphore = assertThrows(WindowsEgressGuardException::class.java) {
            guard.acquireGuardSemaphore { throw problem }
        }
        val luid = assertThrows(WindowsEgressGuardException::class.java) {
            WindowsWfpConditions.resolveInterfaceLuid(3) { throw problem }
        }
        assertSame(problem, semaphore.cause)
        assertSame(problem, luid.cause)
    }

    @Test
    fun `a failed or empty interface conversion never yields a usable adapter identity`() {
        for ((status, luid) in listOf(5 to 47L, 0 to 0L, 0 to 0x123456789L)) {
            kernel.onInt = { name, args ->
                assertEquals("ConvertInterfaceIndexToLuid", name)
                assertEquals(7, args.first())
                val memory = args.last() as Memory
                assertEquals(0L, memory.getLong(0))
                memory.setLong(0, luid)
                status
            }
            if (luid == 0L || status != 0) {
                val failure = assertThrows(WindowsEgressGuardException::class.java) {
                    WindowsWfpConditions.resolveInterfaceLuid(7) { kernel }
                }
                assertTrue(failure.message.orEmpty().contains(if (status == 0) "empty" else "status 5"))
            } else {
                assertEquals(luid, WindowsWfpConditions.resolveInterfaceLuid(7) { kernel })
            }
        }
    }

    @Test
    fun `failed creation never waits and unsuccessful waits close without releasing ownership`() {
        kernel.onPointer = { _, _ -> null }
        assertThrows(WindowsEgressGuardException::class.java) { guard.acquireGuardSemaphore { kernel } }
        assertEquals(listOf("CreateSemaphoreW"), kernel.calls)

        for ((result, message) in listOf(258 to "Another process", -1 to "WaitForSingleObject failed")) {
            configureSemaphore(result)
            val failure = assertThrows(WindowsEgressGuardException::class.java) {
                guard.acquireGuardSemaphore { kernel }
            }
            assertTrue(failure.message.orEmpty().startsWith(message))
            assertEquals(listOf("CreateSemaphoreW", "WaitForSingleObject", "CloseHandle"), kernel.calls)
        }
    }

    @Test
    fun `successful nonblocking global claim releases only once`() {
        configureSemaphore(0)
        val lease = guard.acquireGuardSemaphore { kernel }
        lease.close()
        lease.close()
        assertTrue(lease.isClosed)
        assertEquals(listOf("CreateSemaphoreW", "WaitForSingleObject", "ReleaseSemaphore", "CloseHandle"), kernel.calls)
    }

    private fun configureSemaphore(waitResult: Int) {
        kernel.calls.clear()
        kernel.onPointer = { _, args ->
            assertEquals(listOf(null, 1, 1), args.take(3))
            val name = args.last() as Memory
            val bytes = name.getByteArray(0, name.size().toInt())
            assertEquals("Global\\Ozero.FullTunnel.WfpGuard.v1\u0000", String(bytes, Charsets.UTF_16LE))
            handle
        }
        kernel.onInt = { name, args ->
            assertEquals(handle, args.first())
            when (name) {
                "WaitForSingleObject" -> {
                    assertEquals(0, args.last())
                    waitResult
                }
                "ReleaseSemaphore" -> {
                    assertEquals(listOf(1, null), args.drop(1))
                    1
                }
                "CloseHandle" -> 1
                else -> error("Unexpected kernel call")
            }
        }
    }
}
