package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWfpEngineNativeBoundaryTest {
    @Test
    fun `opens transactions deletes absent filters and closes through fake native api`() {
        val api = FakeApi()
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            engine.transaction { api.calls += "body" }
            engine.deleteFilters(listOf(WindowsEgressGuard.Guid.from(KEY)))
        }

        assertEquals(
            listOf(
                "FwpmEngineOpen0", "FwpmTransactionBegin0", "body", "FwpmTransactionCommit0",
                "FwpmFilterGetByKey0", "FwpmTransactionBegin0", "FwpmFilterDeleteByKey0",
                "FwpmTransactionCommit0", "FwpmEngineClose0",
            ),
            api.calls,
        )
    }

    @Test
    fun `aborts transaction when operation fails and preserves original failure`() {
        val api = FakeApi()
        val engine = WindowsEgressGuard.WfpEngine(api = api)
        val failure = assertThrows(IllegalStateException::class.java) {
            engine.transaction { error("operation failed") }
        }
        assertEquals("operation failed", failure.message)
        assertTrue(api.calls.contains("FwpmTransactionAbort0"))
        engine.close()
    }

    @Test
    fun `open and transaction status errors are surfaced`() {
        val openApi = FakeApi().also { it.statuses["FwpmEngineOpen0"] = 5 }
        assertThrows(WindowsEgressGuardException::class.java) {
            WindowsEgressGuard.WfpEngine(api = openApi)
        }

        val transactionApi = FakeApi().also { it.statuses["FwpmTransactionBegin0"] = 6 }
        WindowsEgressGuard.WfpEngine(api = transactionApi).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) { engine.transaction { } }
        }
        assertTrue(transactionApi.calls.contains("FwpmEngineClose0"))
    }

    private class FakeApi : WindowsEgressGuard.WfpNativeApi {
        val calls = mutableListOf<String>()
        val statuses = mutableMapOf<String, Int>()

        override fun fwpm(name: String, vararg args: Any?): Int {
            calls += name
            if (name == "FwpmEngineOpen0" && statuses[name] == null) {
                (args.last() as Memory).setPointer(0, Pointer.createConstant(0x1234))
            }
            return statuses[name] ?: when (name) {
                "FwpmFilterGetByKey0" -> 0x80320003.toInt()
                "FwpmFilterDeleteByKey0" -> 0x80320003.toInt()
                else -> 0
            }
        }

        override fun fwpmVoid(name: String, vararg args: Any?) {
            calls += name
        }
    }

    private companion object {
        const val KEY = "c5099349-905b-49ce-a765-58b77f2b48a1"
    }
}
