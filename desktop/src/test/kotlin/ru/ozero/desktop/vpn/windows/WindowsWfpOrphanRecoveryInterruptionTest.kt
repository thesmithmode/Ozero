package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWfpOrphanRecoveryInterruptionTest {
    private val markerKey = WindowsEgressGuard.MARKER_FILTER_KEY
    private val provider = WindowsEgressGuard.Guid.from("57a74d0b-7835-4d4e-8d45-747a7dbb6d91")
    private val routes = listOf(
        WindowsEgressGuard.OwnedRoute("0.0.0.0/0", 7, "192.0.2.1", 0),
        WindowsEgressGuard.OwnedRoute("2001:db8::/32", 9, "2001:db8::1", 8),
    )
    private val calls = mutableListOf<String>()
    private val record = WindowsEgressGuard.WfpFilter()
    private lateinit var description: Memory
    private var deleteError = 0

    private fun stage(owned: List<WindowsEgressGuard.OwnedRoute>) {
        val marker = WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), listOf(markerKey), owned)
        val text = WindowsEgressGuard.RECOVERY_PREFIX + marker.encode()
        description = Memory((text.length + 1L) * Native.WCHAR_SIZE).also { it.setWideString(0, text) }
        record.apply {
            filterKey = WindowsEgressGuard.Guid.from(markerKey)
            providerKey = provider.pointer
            subLayerKey = WindowsEgressGuard.Guid.from("78f469e2-e566-42ee-9f1a-6bc72d5d09bb")
            flags = 1
            displayData.description = description
            displayData.write()
            write()
        }
    }

    private val api = object : WindowsEgressGuard.WfpNativeApi {
        override fun fwpm(name: String, vararg args: Any?): Int {
            calls += name
            when (name) {
                "FwpmEngineOpen0" -> (args.last() as Pointer).setPointer(0, Pointer(17L))
                "FwpmFilterGetByKey0" -> (args.last() as Pointer).setPointer(0, record.pointer)
                "FwpmFilterDeleteByKey0" -> {
                    assertEquals(markerKey, WindowsEgressGuard.Guid(args[1] as Pointer).also { it.read() }.toString())
                    return deleteError
                }
                "FwpmTransactionBegin0", "FwpmTransactionCommit0", "FwpmTransactionAbort0", "FwpmEngineClose0" -> Unit
                else -> throw AssertionError(name)
            }
            return 0
        }

        override fun fwpmVoid(name: String, vararg args: Any?) {
            assertEquals("FwpmFreeMemory0", name)
            assertEquals(record.pointer, (args.single() as Pointer).getPointer(0))
            calls += name
        }
    }

    private fun recover(restore: (WindowsEgressGuard.OwnedRoute) -> Unit) {
        val method = WindowsEgressGuard::class.java.getDeclaredMethod(
            "recoverPreviousLease", WindowsEgressGuard.WfpEngine::class.java, Function1::class.java,
        ).apply { isAccessible = true }
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            try {
                method.invoke(WindowsEgressGuard, engine, restore)
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        }
    }

    @Test
    fun `cancelled restoration leaves filters intact until all recorded routes can be replayed`() {
        stage(routes)
        val restored = mutableListOf<WindowsEgressGuard.OwnedRoute>()
        val cancel = CancellationException("route restoration interrupted")
        assertSame(
            cancel,
            assertThrows(CancellationException::class.java) {
                recover { route ->
                    if (route == routes.first()) throw cancel
                    restored += route
                }
            }
        )
        assertEquals(listOf(routes.last()), restored)
        assertEquals(listOf("FwpmEngineOpen0", "FwpmFilterGetByKey0", "FwpmFreeMemory0", "FwpmEngineClose0"), calls)
        recover { restored += it }
        assertEquals(listOf(routes.last()) + routes.reversed(), restored)
        assertEquals(
            listOf("FwpmTransactionBegin0", "FwpmFilterDeleteByKey0", "FwpmTransactionCommit0", "FwpmEngineClose0"),
            calls.takeLast(4),
        )
    }

    @Test
    fun `failed marker delete aborts recovery and retry verifies ownership again`() {
        stage(routes)
        deleteError = 5
        val restored = mutableListOf<WindowsEgressGuard.OwnedRoute>()
        assertThrows(WindowsEgressGuardException::class.java) { recover { restored += it } }
        assertEquals(listOf("FwpmTransactionAbort0", "FwpmEngineClose0"), calls.takeLast(2))
        assertFalse("FwpmTransactionCommit0" in calls)
        deleteError = 0
        recover { restored += it }
        assertEquals(routes.reversed() + routes.reversed(), restored)
        assertEquals(4, calls.count { it == "FwpmFilterGetByKey0" })
        assertEquals(4, calls.count { it == "FwpmFreeMemory0" })
        assertEquals(1, calls.count { it == "FwpmTransactionCommit0" })
    }

    @Test
    fun `single invalid metric rejects the entire marker before the first route callback`() {
        stage(listOf(routes.first().copy(routeMetric = -1), routes.last()))
        val failure = assertThrows(WindowsEgressGuardException::class.java) {
            recover { throw AssertionError("Unexpected route change") }
        }
        assertTrue(failure.cause is IllegalArgumentException)
        assertEquals(listOf("FwpmEngineOpen0", "FwpmFilterGetByKey0", "FwpmFreeMemory0", "FwpmEngineClose0"), calls)
    }
}
