package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class WindowsWfpEngineOwnershipRecoveryTest {
    private val retainedNativeMemory = mutableListOf<Any>()

    @Test
    fun `marker identifier remains stable across updates`() {
        assertEquals("c5099349-905b-49ce-a765-58b77f2b48a1", WindowsEgressGuard.MARKER_FILTER_KEY)
    }

    @Test
    fun `adds persistent provider and sublayer with expected flags and priority`() {
        val api = FakeApi()
        val engine = WindowsEgressGuard.WfpEngine(api = api)
        invokePrivate("ensureProviderAndSublayer", engine)
        val provider = WindowsEgressGuard.WfpProvider(api.addedProvider!!).also { it.read() }
        val sublayer = WindowsEgressGuard.WfpSublayer(api.addedSublayer!!).also { it.read() }
        assertEquals(1, provider.flags)
        assertEquals("57a74d0b-7835-4d4e-8d45-747a7dbb6d91", provider.providerKey.toString())
        assertUtf16(provider.displayData.name, "Ozero full-tunnel egress guard")
        assertUtf16(provider.displayData.description, "Persistent owner-specific WFP provider")
        assertEquals(1, sublayer.flags)
        assertEquals(0xFFFF, sublayer.weight.toInt() and 0xFFFF)
        assertEquals("78f469e2-e566-42ee-9f1a-6bc72d5d09bb", sublayer.subLayerKey.toString())
        assertEquals(
            "57a74d0b-7835-4d4e-8d45-747a7dbb6d91",
            WindowsEgressGuard.Guid(sublayer.providerKey!!).also { it.read() }.toString(),
        )
        assertUtf16(sublayer.displayData.description, "Persistent egress guard filter sublayer")
        assertEquals(1, api.calls.count { it == "FwpmTransactionBegin0" })
        assertEquals(1, api.calls.count { it == "FwpmTransactionCommit0" })
        engine.close()
    }

    @Test
    fun `provider and sublayer add failures abort their transactions`() {
        listOf("FwpmProviderAdd0", "FwpmSubLayerAdd0").forEach { failingFunction ->
            val api = FakeApi().also { it.statuses[failingFunction] = 5 }
            val engine = WindowsEgressGuard.WfpEngine(api = api)
            assertThrows(WindowsEgressGuardException::class.java) {
                invokePrivate("ensureProviderAndSublayer", engine)
            }
            assertTrue(api.calls.contains("FwpmTransactionAbort0"), failingFunction)
            assertFalse(api.calls.contains("FwpmTransactionCommit0"), failingFunction)
            engine.close()
        }
    }

    @Test
    fun `accepts persistent provider and compatible sublayer without readding`() {
        val api = FakeApi().apply {
            providerRecord = provider()
            sublayerRecord = sublayer()
        }
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            assertTrue(engine.providerExists())
            assertTrue(engine.sublayerExists())
            invokePrivate("ensureProviderAndSublayer", engine)
        }
        assertFalse(api.calls.contains("FwpmProviderAdd0"))
        assertFalse(api.calls.contains("FwpmSubLayerAdd0"))
        assertEquals(4, api.calls.count { it == "FwpmFreeMemory0" })
    }

    @Test
    fun `rejects incompatible provider and sublayer metadata`() {
        val wrongProvider = provider().apply {
            flags = 0
            write()
        }
        val providerApi = FakeApi().apply { providerRecord = wrongProvider }
        WindowsEgressGuard.WfpEngine(api = providerApi).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) { engine.providerExists() }
        }

        val wrongSublayer = sublayer().apply {
            weight = 1
            write()
        }
        val sublayerApi = FakeApi().apply { sublayerRecord = wrongSublayer }
        WindowsEgressGuard.WfpEngine(api = sublayerApi).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) { engine.sublayerExists() }
        }
    }

    @Test
    fun `reads marker and recovers routes in reverse order before owned filter deletion`() {
        val routes = listOf(
            WindowsEgressGuard.OwnedRoute("0.0.0.0/0", 12, "192.0.2.1", 5),
            WindowsEgressGuard.OwnedRoute("10.0.0.0/8", 13, "10.0.0.1", 6),
        )
        val keys = listOf(WindowsEgressGuard.MARKER_FILTER_KEY, FILTER_KEY)
        val record = WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), keys, routes)
        val api = FakeApi().apply { markerRecord = filter(FILTER_KEY_MARKER, record) }
        val recovered = mutableListOf<WindowsEgressGuard.OwnedRoute>()
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            assertEquals(record, engine.readMarker())
            invokePrivate("recoverPreviousLease", engine) { route: WindowsEgressGuard.OwnedRoute ->
                recovered += route
            }
        }
        assertEquals(routes.reversed(), recovered)
        assertEquals(2, api.calls.count { it == "FwpmFilterDeleteByKey0" })
        assertEquals(3, api.calls.count { it == "FwpmFreeMemory0" })
    }

    @Test
    fun `refuses foreign filter ownership and marker with wrong owner`() {
        val foreignProvider = WindowsEgressGuard.Guid.from(OTHER_PROVIDER)
        retainedNativeMemory += foreignProvider
        val foreign = filter(
            FILTER_KEY,
            WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), listOf(FILTER_KEY), emptyList()),
        )
            .apply {
                providerKey = foreignProvider.pointer
                write()
            }
        val api = FakeApi().apply { ownedFilter = foreign }
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) {
                engine.deleteFilters(listOf(WindowsEgressGuard.Guid.from(FILTER_KEY)))
            }
            assertEquals(0, api.calls.count { it == "FwpmFilterDeleteByKey0" })
        }

        val foreignMarkerProvider = WindowsEgressGuard.Guid.from(OTHER_PROVIDER)
        retainedNativeMemory += foreignMarkerProvider
        val foreignMarker = filter(
            FILTER_KEY_MARKER,
            WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), listOf(FILTER_KEY_MARKER), emptyList()),
        )
            .apply {
                providerKey = foreignMarkerProvider.pointer
                write()
            }
        WindowsEgressGuard.WfpEngine(api = FakeApi().apply { markerRecord = foreignMarker }).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) { engine.readMarker() }
        }
    }

    @Test
    fun `missing marker returns null and unexpected lookup error propagates`() {
        WindowsEgressGuard.WfpEngine(api = FakeApi()).use { engine ->
            assertEquals(null, engine.readMarker())
            assertFalse(engine.filterExists(WindowsEgressGuard.Guid.from(FILTER_KEY)))
        }
        val errorApi = FakeApi().apply { statuses["FwpmFilterGetByKey0"] = 5 }
        WindowsEgressGuard.WfpEngine(api = errorApi).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) { engine.readMarker() }
        }
    }

    @Test
    fun `missing marker only allows recovery when no provider filters remain`() {
        for (count in listOf(null, 0, 1)) {
            val api = FakeApi().apply {
                if (count != null) providerRecord = provider()
                filtersFound = count ?: 0
            }
            WindowsEgressGuard.WfpEngine(api = api).use { engine ->
                fun recover() = invokePrivate("recoverPreviousLease", engine) { _: WindowsEgressGuard.OwnedRoute ->
                    error("No route should be recovered")
                }
                if (count == 1) {
                    val failure = assertThrows(WindowsEgressGuardException::class.java) { recover() }
                    assertTrue(failure.message.orEmpty().contains("without a recovery marker"))
                } else {
                    recover()
                }
            }
            assertEquals(count != null, "FwpmFilterDestroyEnumHandle0" in api.calls)
            assertFalse("FwpmFilterDeleteByKey0" in api.calls)
        }
    }

    @Test
    fun `incompatible persistent objects free the record before refusing ownership`() {
        val foreign = WindowsEgressGuard.Guid.from(OTHER_PROVIDER)
        retainedNativeMemory += foreign
        val changes = listOf<WindowsEgressGuard.WfpSublayer.() -> Unit>(
            { subLayerKey = foreign },
            { providerKey = null },
            { providerKey = foreign.pointer },
            { flags = 0 },
        )
        for (change in changes) {
            val api = FakeApi().apply { sublayerRecord = sublayer().apply(change).apply { write() } }
            WindowsEgressGuard.WfpEngine(api = api).use { engine ->
                assertThrows(WindowsEgressGuardException::class.java) { engine.sublayerExists() }
            }
            assertEquals(1, api.calls.count { it == "FwpmFreeMemory0" })
        }
        val api = FakeApi().apply {
            providerRecord = provider().apply {
                providerKey = foreign
                write()
            }
        }
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) { engine.providerExists() }
        }
        assertEquals(1, api.calls.count { it == "FwpmFreeMemory0" })
    }

    @Test
    fun `filter mutations cannot trigger partial deletion or leave borrowed records allocated`() {
        val keys = listOf(FILTER_KEY_MARKER, FILTER_KEY)
        val record = WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), keys, emptyList())
        val changes = listOf<WindowsEgressGuard.WfpFilter.() -> Unit>(
            { filterKey = WindowsEgressGuard.Guid.from(OTHER_PROVIDER) },
            { providerKey = null },
            { subLayerKey = WindowsEgressGuard.Guid.from(OTHER_PROVIDER) },
            { flags = 0 },
        )
        for (change in changes) {
            val api = FakeApi().apply {
                markerRecord = filter(FILTER_KEY_MARKER, record)
                ownedFilter = filter(FILTER_KEY, record).apply(change).apply { write() }
            }
            WindowsEgressGuard.WfpEngine(api = api).use { engine ->
                assertThrows(WindowsEgressGuardException::class.java) {
                    engine.deleteFilters(keys.map { WindowsEgressGuard.Guid.from(it) })
                }
            }
            assertEquals(2, api.calls.count { it == "FwpmFreeMemory0" })
            assertFalse("FwpmTransactionBegin0" in api.calls)
            assertFalse("FwpmFilterDeleteByKey0" in api.calls)
        }
    }

    @Test
    fun `missing marker fields and foreign sublayer fail before recovery`() {
        val record = WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), listOf(FILTER_KEY_MARKER), emptyList())
        val changes = listOf<WindowsEgressGuard.WfpFilter.() -> Unit>(
            { providerKey = null },
            { subLayerKey = WindowsEgressGuard.Guid.from(OTHER_PROVIDER) },
            { displayData.description = null },
        )
        for (change in changes) {
            val api = FakeApi().apply {
                markerRecord = filter(FILTER_KEY_MARKER, record).apply(change).apply { write() }
            }
            WindowsEgressGuard.WfpEngine(api = api).use { engine ->
                assertThrows(WindowsEgressGuardException::class.java) { engine.readMarker() }
            }
            assertEquals(1, api.calls.count { it == "FwpmFreeMemory0" })
        }
    }

    @Test
    fun `deletion checks the input count before deduplication and deletes each key once`() {
        val key = WindowsEgressGuard.Guid.from(FILTER_KEY)
        val api = FakeApi().apply { statuses["FwpmFilterDeleteByKey0"] = 0 }
        WindowsEgressGuard.WfpEngine(dynamicSession = true, api = api).use { engine ->
            assertThrows(IllegalArgumentException::class.java) { engine.deleteFilters(emptyList()) }
            assertThrows(IllegalArgumentException::class.java) { engine.deleteFilters(List(1025) { key }) }
            engine.deleteFilters(List(1024) { key })
        }
        assertEquals(1, api.calls.count { it == "FwpmFilterGetByKey0" })
        assertEquals(1, api.calls.count { it == "FwpmFilterDeleteByKey0" })
        assertEquals(1, api.calls.count { it == "FwpmTransactionCommit0" })
    }

    private fun invokePrivate(name: String, engine: WindowsEgressGuard.WfpEngine, callback: Any? = null) {
        val params = if (callback == null) {
            arrayOf(WindowsEgressGuard.WfpEngine::class.java)
        } else {
            arrayOf(WindowsEgressGuard.WfpEngine::class.java, Function1::class.java)
        }
        val method = WindowsEgressGuard::class.java.getDeclaredMethod(name, *params)
        method.isAccessible = true
        try {
            if (callback == null) {
                method.invoke(WindowsEgressGuard, engine)
            } else {
                method.invoke(WindowsEgressGuard, engine, callback)
            }
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    }

    private fun assertUtf16(pointer: Pointer?, expected: String) {
        val actual = pointer!!.getByteArray(0L, expected.toByteArray(Charsets.UTF_16LE).size + 2)
        val expectedBytes = expected.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0)
        assertTrue(expectedBytes.contentEquals(actual), "expected null terminated UTF-16LE WFP string")
    }

    private class FakeApi : WindowsEgressGuard.WfpNativeApi {
        val calls = mutableListOf<String>()
        val statuses = mutableMapOf<String, Int>()
        var filtersFound = 0
        var providerRecord: WindowsEgressGuard.WfpProvider? = null
        var sublayerRecord: WindowsEgressGuard.WfpSublayer? = null
        var markerRecord: WindowsEgressGuard.WfpFilter? = null
        var ownedFilter: WindowsEgressGuard.WfpFilter? = null
        var addedProvider: Pointer? = null
        var addedSublayer: Pointer? = null

        override fun fwpm(name: String, vararg args: Any?): Int {
            calls += name
            if (name == "FwpmEngineOpen0") (args.last() as Memory).setPointer(0, Pointer.createConstant(0x1234))
            if (name == "FwpmProviderAdd0") addedProvider = args[1] as Pointer
            if (name == "FwpmSubLayerAdd0") addedSublayer = args[1] as Pointer
            when (name) {
                "FwpmFilterCreateEnumHandle0" -> (args.last() as Memory).setPointer(0, Pointer.createConstant(0x5678))
                "FwpmFilterEnum0" -> (args.last() as Memory).setInt(0, filtersFound)
                "FwpmProviderGetByKey0" -> output(args.last(), providerRecord, FWP_PROVIDER_NOT_FOUND)
                "FwpmSubLayerGetByKey0" -> output(args.last(), sublayerRecord, FWP_SUBLAYER_NOT_FOUND)
                "FwpmFilterGetByKey0" -> {
                    val key = WindowsEgressGuard.Guid(args[1] as Pointer).also { it.read() }.toString()
                    val result = if (key == FILTER_KEY_MARKER) markerRecord else ownedFilter
                    output(args.last(), result, FWP_FILTER_NOT_FOUND)
                }
            }
            return statuses[name] ?: defaultStatus(name, args)
        }

        private fun defaultStatus(name: String, args: Array<out Any?>): Int = when (name) {
            "FwpmProviderGetByKey0" -> if (providerRecord == null) FWP_PROVIDER_NOT_FOUND else 0
            "FwpmSubLayerGetByKey0" -> if (sublayerRecord == null) FWP_SUBLAYER_NOT_FOUND else 0
            "FwpmFilterGetByKey0" -> {
                val key = WindowsEgressGuard.Guid(args[1] as Pointer).also { it.read() }.toString()
                val record = if (key == FILTER_KEY_MARKER) markerRecord else ownedFilter
                if (record != null) 0 else FWP_FILTER_NOT_FOUND
            }
            "FwpmFilterDeleteByKey0" -> FWP_FILTER_NOT_FOUND
            else -> 0
        }

        override fun fwpmVoid(name: String, vararg args: Any?) {
            calls += name
        }

        private fun output(out: Any?, record: com.sun.jna.Structure?, @Suppress("UNUSED_PARAMETER") notFound: Int) {
            if (record != null) (out as Memory).setPointer(0, record.pointer)
        }
    }

    private companion object {
        val FILTER_KEY = UUID(0L, 2L).toString()
        val FILTER_KEY_MARKER = WindowsEgressGuard.MARKER_FILTER_KEY
        const val OTHER_PROVIDER = "00000000-0000-0000-0000-000000000001"
        const val FWP_PROVIDER_NOT_FOUND = 0x80320005.toInt()
        const val FWP_SUBLAYER_NOT_FOUND = 0x80320007.toInt()
        const val FWP_FILTER_NOT_FOUND = 0x80320003.toInt()
        val nativeReferences = mutableListOf<Any>()

        fun provider() = WindowsEgressGuard.WfpProvider().apply {
            providerKey = WindowsEgressGuard.Guid.from("57a74d0b-7835-4d4e-8d45-747a7dbb6d91")
            flags = 1
            write()
        }

        fun sublayer() = WindowsEgressGuard.WfpSublayer().apply {
            subLayerKey = WindowsEgressGuard.Guid.from("78f469e2-e566-42ee-9f1a-6bc72d5d09bb")
            val providerGuid = WindowsEgressGuard.Guid.from("57a74d0b-7835-4d4e-8d45-747a7dbb6d91")
            nativeReferences += providerGuid
            providerKey = providerGuid.pointer
            flags = 1
            weight = 0xFFFF.toShort()
            write()
        }

        fun filter(key: String, record: WindowsEgressGuard.RecoveryRecord) = WindowsEgressGuard.WfpFilter().apply {
            filterKey = WindowsEgressGuard.Guid.from(key)
            val providerGuid = WindowsEgressGuard.Guid.from("57a74d0b-7835-4d4e-8d45-747a7dbb6d91")
            nativeReferences += providerGuid
            providerKey = providerGuid.pointer
            subLayerKey = WindowsEgressGuard.Guid.from("78f469e2-e566-42ee-9f1a-6bc72d5d09bb")
            flags = 1
            val description = WindowsEgressGuard.RECOVERY_PREFIX + record.encode()
            val descriptionMemory = Memory((description.length + 1L) * Native.WCHAR_SIZE).apply {
                setWideString(0, description)
            }
            nativeReferences += descriptionMemory
            displayData.description = descriptionMemory
            displayData.write()
            write()
        }
    }
}
