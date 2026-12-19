package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.WindowsEgressGuardRequest
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.Guid
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.WfpFilter
import java.util.concurrent.atomic.AtomicBoolean

class WindowsPersistentGuardInstallationTest {
    private val active = AtomicBoolean()
    private val api = RecordingWfpApi()
    private val lifecycle = WindowsGuardLifecycle(active) {
        WindowsEgressGuard.SemaphoreLease(
            releaseSemaphore = {
                api.calls += "release"
                1
            },
            closeHandle = { 1 },
        )
    }
    private val request = WindowsEgressGuardRequest(
        tunnelInterfaceIndex = 7,
        bypassEndpoints = listOf(WindowsEgressGuard.BypassEndpoint("192.0.2.1", 3, true)),
        ownedRoutes = listOf(WindowsEgressGuard.OwnedRoute("0.0.0.0/0", 7, "0.0.0.0", 10)),
        protectedNetworks = emptyList(),
        permittedEgressInterfaceIndices = listOf(8),
        warpTelegramEndpoints = emptyList(),
        recoverRoute = { error("Unexpected orphan route") },
    )

    private fun install(
        candidate: WindowsEgressGuardRequest = request,
        resolve: (Int) -> Long = { it.toLong() },
    ) = WindowsEgressGuard.installPersistentGuard(
        candidate,
        lifecycle,
        { WindowsEgressGuard.WfpEngine(api = api) },
        resolve,
    )

    @Test
    fun `access errors while checking WFP ownership never count as missing records`() {
        for (operation in listOf("FwpmFilterGetByKey0", "FwpmProviderGetByKey0", "FwpmSubLayerGetByKey0")) {
            api.calls.clear()
            api.failAt = operation
            val failure = assertThrows(WindowsEgressGuardException::class.java) { install() }
            assertTrue(failure.message.orEmpty().contains(operation))
            assertFalse("FwpmFilterAdd0" in api.calls)
            assertFalse("FwpmSubLayerAdd0" in api.calls)
            assertFalse("FwpmTransactionCommit0" in api.calls)
            assertEquals(listOf("FwpmEngineClose0", "release"), api.calls.takeLast(2))
            assertFalse(active.get())
        }
    }

    @Test
    fun `persistent marker records every filter and missing metadata prevents premature release`() {
        val interfaces = mutableSetOf<Int>()
        val lease = install {
            interfaces += it
            it.toLong()
        }
        assertEquals(setOf(7, 3, 8), interfaces)
        assertTrue(active.get())
        assertEquals(2, api.calls.count { it == "FwpmTransactionCommit0" })
        assertEquals(WindowsEgressGuard.MARKER_FILTER_KEY, api.records.keys.last())
        val recovery = WindowsEgressGuard.RecoveryRecord.decode(api.description.getWideString(0))
        assertEquals(request.ownedRoutes, recovery.routes)
        assertEquals(api.records.keys.toList(), recovery.filterKeys)
        assertTrue(api.records.values.all { it.flags and 1 != 0 })

        assertThrows(WindowsEgressGuardException::class.java) { install() }
        assertEquals(1, api.calls.count { it == "FwpmEngineOpen0" })
        api.hideMarker = true
        val missing = assertThrows(WindowsEgressGuardException::class.java) { lease.close() }
        assertTrue(missing.message.orEmpty().contains("marker disappeared"))
        assertTrue(active.get())
        assertTrue(api.deleted.isEmpty())
        assertFalse("release" in api.calls)

        api.hideMarker = false
        lease.close()
        lease.close()
        assertFalse(active.get())
        assertEquals(recovery.filterKeys, api.deleted)
        assertEquals(1, api.calls.count { it == "release" })
        assertEquals(listOf("FwpmEngineClose0", "release"), api.calls.takeLast(2))
    }

    @Test
    fun `combined filter limit is checked before any filter is submitted`() {
        val networks = List(512) { "10.${it / 256}.${it % 256}.0/24" }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            install(request.copy(protectedNetworks = networks))
        }
        assertEquals("Windows WFP guard has too many filters", failure.message)
        assertFalse("FwpmFilterAdd0" in api.calls)
        assertEquals(listOf("FwpmEngineClose0", "release"), api.calls.takeLast(2))
        assertFalse(active.get())
    }

    @Test
    fun `native installation failures abort the transaction and release ownership`() {
        for (operation in listOf("FwpmProviderAdd0", "FwpmSubLayerAdd0", "FwpmFilterAdd0")) {
            api.failAt = operation
            val failure = assertThrows(WindowsEgressGuardException::class.java) { install() }
            assertTrue(failure.message.orEmpty().contains(operation))
            assertEquals(
                listOf(operation, "FwpmTransactionAbort0", "FwpmEngineClose0", "release"),
                api.calls.takeLast(4),
            )
            assertFalse(active.get())
        }
    }

    @Test
    fun `unexpected interface resolution errors preserve cause and release ownership`() {
        val lookup = IllegalStateException("missing interface")
        val failure = assertThrows(WindowsEgressGuardException::class.java) { install { throw lookup } }
        assertSame(lookup, failure.cause)
        assertFalse("FwpmFilterAdd0" in api.calls)
        assertEquals(listOf("FwpmEngineClose0", "release"), api.calls.takeLast(2))
        assertFalse(active.get())
    }

    private class RecordingWfpApi : WindowsEgressGuard.WfpNativeApi {
        val calls = mutableListOf<String>()
        val records = linkedMapOf<String, WfpFilter>()
        val deleted = mutableListOf<String>()
        lateinit var description: Memory
        var hideMarker = false
        var failAt: String? = null

        override fun fwpm(name: String, vararg args: Any?): Int {
            calls += name
            if (name == failAt) return 5
            when (name) {
                "FwpmEngineOpen0" -> (args.last() as Pointer).setPointer(0, Pointer(17))
                "FwpmProviderGetByKey0" -> return 0x80320005.toInt()
                "FwpmSubLayerGetByKey0" -> return 0x80320007.toInt()
                "FwpmFilterAdd0" -> retain(WfpFilter(args[1] as Pointer).also { it.read() })
                "FwpmFilterGetByKey0" -> {
                    val key = Guid(args[1] as Pointer).also { it.read() }.toString()
                    if (hideMarker && key == WindowsEgressGuard.MARKER_FILTER_KEY) return 0x80320003.toInt()
                    val record = records[key] ?: return 0x80320003.toInt()
                    (args.last() as Pointer).setPointer(0, record.pointer)
                }
                "FwpmFilterDeleteByKey0" -> deleted += Guid(args[1] as Pointer).also { it.read() }.toString()
                "FwpmProviderAdd0", "FwpmSubLayerAdd0", "FwpmEngineClose0",
                "FwpmTransactionBegin0", "FwpmTransactionCommit0", "FwpmTransactionAbort0" -> Unit
                else -> error("Unexpected call to $name")
            }
            return 0
        }

        private fun retain(source: WfpFilter) {
            val key = source.filterKey.toString()
            val record = WfpFilter()
            record.filterKey = Guid.from(key)
            record.subLayerKey = Guid.from(source.subLayerKey.toString())
            record.providerKey = source.providerKey
            record.flags = source.flags
            if (key == WindowsEgressGuard.MARKER_FILTER_KEY) {
                val pointer = requireNotNull(source.displayData.description)
                val size = (0 until 32768).first { pointer.getShort(it * 2L).toInt() == 0 }
                val text = pointer.getByteArray(0, size * 2).toString(Charsets.UTF_16LE)
                description = Memory((text.length + 1L) * Native.WCHAR_SIZE).also { it.setWideString(0, text) }
                record.displayData.description = description
            }
            record.write()
            records[key] = record
        }

        override fun fwpmVoid(name: String, vararg args: Any?) {
            assertEquals("FwpmFreeMemory0", name)
        }
    }
}
