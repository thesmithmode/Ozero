package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWfpTransactionInterruptionTest {
    private val calls = mutableListOf<String>()
    private val faults = mutableMapOf<String, Throwable>()
    private val statuses = mutableMapOf<String, Int>()
    private val engineHandle = Pointer(0x101L)
    private val record = Memory(4096).apply { clear() }
    private val enumHandle = Pointer(0x303L)
    private val api = object : WindowsEgressGuard.WfpNativeApi {
        override fun fwpm(name: String, vararg args: Any?): Int {
            calls += name
            faults.remove(name)?.let { throw it }
            statuses.remove(name)?.let { return it }
            if (name != "FwpmEngineOpen0") assertEquals(engineHandle, args.first())
            when (name) {
                "FwpmEngineOpen0" -> (args.last() as Pointer).setPointer(0, engineHandle)
                "FwpmFilterGetByKey0" -> (args.last() as Pointer).setPointer(0, record)
                "FwpmFilterCreateEnumHandle0" -> (args.last() as Pointer).setPointer(0, enumHandle)
                "FwpmFilterEnum0" -> {
                    assertEquals(enumHandle, args[1])
                    (args[3] as Pointer).setPointer(0, record)
                    (args[4] as Pointer).setInt(0, 0)
                }
                "FwpmFilterDestroyEnumHandle0" -> assertEquals(enumHandle, args[1])
                "FwpmTransactionBegin0", "FwpmTransactionCommit0", "FwpmTransactionAbort0", "FwpmEngineClose0" -> Unit
                else -> throw AssertionError(name)
            }
            return 0
        }

        override fun fwpmVoid(name: String, vararg args: Any?) {
            assertEquals("FwpmFreeMemory0", name)
            assertEquals(record, (args.single() as Pointer).getPointer(0))
            calls += name
        }
    }

    @Test
    fun `native abort and engine close exceptions preserve original cancellation and suppression order`() {
        val cancelled = CancellationException("shutdown")
        val abort = IOException("abort failed")
        val close = IOException("close failed")
        faults["FwpmTransactionAbort0"] = abort
        faults["FwpmEngineClose0"] = close
        val engine = WindowsEgressGuard.WfpEngine(api = api)
        val result = assertThrows(CancellationException::class.java) {
            engine.use { it.transaction { throw cancelled } }
        }
        assertSame(cancelled, result)
        assertEquals(listOf(abort, close), result.suppressed.toList())
        engine.close()
        engine.close()
        assertEquals(
            listOf(
                "FwpmEngineOpen0", "FwpmTransactionBegin0", "FwpmTransactionAbort0",
                "FwpmEngineClose0", "FwpmEngineClose0",
            ),
            calls,
        )
    }

    @Test
    fun `lost commit result aborts once and later transaction may commit independently`() {
        val interrupted = CancellationException("shutdown during commit")
        faults["FwpmTransactionCommit0"] = interrupted
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            var applied = 0
            assertSame(
                interrupted,
                assertThrows(CancellationException::class.java) {
                    engine.transaction { applied++ }
                }
            )
            engine.transaction { applied++ }
            assertEquals(2, applied)
            assertEquals(1, calls.count { it == "FwpmTransactionAbort0" })
            assertEquals("FwpmTransactionCommit0", calls.last())
        }
    }

    @Test
    fun `existence probe frees only returned records and distinguishes concurrent deletion from native denial`() {
        val key = WindowsEgressGuard.Guid.from(UUID.randomUUID())
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            assertTrue(engine.filterExists(key))
            statuses["FwpmFilterGetByKey0"] = 0x80320003.toInt()
            assertFalse(engine.filterExists(key))
            statuses["FwpmFilterGetByKey0"] = 5
            assertThrows(WindowsEgressGuardException::class.java) { engine.filterExists(key) }
            assertEquals(1, calls.count { it == "FwpmFreeMemory0" })
            assertEquals(3, calls.count { it == "FwpmFilterGetByKey0" })
        }
    }

    @Test
    fun `empty enumeration releases its allocation before destroy failure and can be reopened`() {
        statuses["FwpmFilterDestroyEnumHandle0"] = 5
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            val failure = assertThrows(WindowsEgressGuardException::class.java) { engine.hasProviderFilters() }
            assertTrue(failure.message.orEmpty().contains("FwpmFilterDestroyEnumHandle0"))
            assertEquals(listOf("FwpmFreeMemory0", "FwpmFilterDestroyEnumHandle0"), calls.takeLast(2))
            assertFalse(engine.hasProviderFilters())
            assertEquals(2, calls.count { it == "FwpmFilterCreateEnumHandle0" })
            assertEquals(2, calls.count { it == "FwpmFreeMemory0" })
            assertEquals(2, calls.count { it == "FwpmFilterDestroyEnumHandle0" })
        }
    }
}
