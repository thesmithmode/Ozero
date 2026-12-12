package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.WString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceHostRequestLifecycleMatrixTest {
    @Test
    fun `pipe creation configures a single local duplex endpoint and releases descriptor`() {
        val descriptor = Pointer(0x1111)
        val pipe = Pointer(0x2222)
        val events = mutableListOf<String>()
        val native = LifecycleFake(
            kernelPointer = { name, args ->
                when (name) {
                    "CreateNamedPipeW" -> {
                        events += "create"
                        assertEquals("\\\\.\\pipe\\OzeroNetworkBroker", (args[0] as WString).toString())
                        assertEquals(0x3, args[1]) // duplex
                        assertEquals(0x9, args[2]) // reject remote clients, nonblocking listener
                        assertEquals(1, args[3])
                        assertSame(attributes, args[7])
                        pipe
                    }
                    "LocalFree" -> {
                        events += "free:${Pointer.nativeValue(args[0] as Pointer)}"
                        null
                    }
                    else -> error("Unexpected pointer call: $name")
                }
            },
        )

        assertSame(pipe, WindowsNetworkServiceHost.WinApi(native).createPipe(descriptor, attributes))
        assertEquals(listOf("create", "free:4369"), events)
    }

    @Test
    fun `failed pipe creation frees descriptor for null invalid and thrown native outcomes`() {
        val descriptor = Pointer(0x1111)
        val invalidHandles = listOf<Pointer?>(null, Pointer(-1L))
        invalidHandles.forEach { handle ->
            val events = mutableListOf<String>()
            val native = LifecycleFake(kernelPointer = { name, _ ->
                events += name
                if (name == "CreateNamedPipeW") handle else null
            })
            val failure = assertThrows(IllegalStateException::class.java) {
                WindowsNetworkServiceHost.WinApi(native).createPipe(descriptor, attributes)
            }
            assertTrue(failure.message.orEmpty().contains("Could not create the local broker pipe"))
            assertEquals(listOf("CreateNamedPipeW", "LocalFree"), events)
        }

        val thrownEvents = mutableListOf<String>()
        val thrown = LifecycleFake(kernelPointer = { name, _ ->
            thrownEvents += name
            if (name == "CreateNamedPipeW") error("native create failure") else null
        })
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkServiceHost.WinApi(thrown).createPipe(descriptor, attributes)
        }
        assertEquals(listOf("CreateNamedPipeW", "LocalFree"), thrownEvents)
    }

    @Test
    fun `service status lifecycle forwards every state despite native status failures`() {
        val native = LifecycleFake(advapiInt = { name, args ->
            assertEquals("SetServiceStatus", name)
            assertEquals(0x3333L, Pointer.nativeValue(args[0] as Pointer))
            val memory = args[1] as Memory
            assertEquals(0x10, memory.getInt(0))
            assertEquals(0, memory.getInt(12))
            assertEquals(0, memory.getInt(16))
            assertEquals(0, memory.getInt(20))
            0 // SCM status update failure is intentionally non-fatal to the host loop.
        })
        val host = WindowsNetworkServiceHost.WinApi(native).apply { statusHandle = Pointer(0x3333) }

        listOf(
            Triple(2, 0, 30_000), // start pending
            Triple(4, 5, 0), // running, accepts stop and shutdown
            Triple(3, 0, 30_000), // stop pending
            Triple(1, 0, 0), // stopped
        ).forEach { (state, controls, waitHint) ->
            host.serviceStatus(state, controls, waitHint)
            val args = native.statuses.last()
            val status = args[1] as Memory
            assertEquals(state, status.getInt(4))
            assertEquals(controls, status.getInt(8))
            assertEquals(waitHint, status.getInt(24))
        }
        assertEquals(4, native.statuses.size)
    }

    private class LifecycleFake(
        private val kernelPointer: (String, Array<out Any?>) -> Pointer? = { name, _ -> error("Unexpected $name") },
        private val advapiInt: (String, Array<out Any?>) -> Int = { name, _ -> error("Unexpected $name") },
    ) : WindowsNetworkServiceNativeCalls {
        val statuses = mutableListOf<Array<out Any?>>()

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = error("Unexpected kernel32 call: $name")
        override fun advapiInt(name: String, arguments: Array<out Any?>): Int {
            statuses += arguments
            return advapiInt.invoke(name, arguments)
        }
        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? =
            kernelPointer.invoke(name, arguments)
        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? =
            error("Unexpected advapi32 call: $name")
        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error("Unexpected WTS call: $name")
        override fun lastError(): Int = 5
    }

    private companion object {
        val attributes = Memory(24)
    }
}
