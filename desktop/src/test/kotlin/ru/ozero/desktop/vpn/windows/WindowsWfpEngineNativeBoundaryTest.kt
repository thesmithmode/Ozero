package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.UUID

class WindowsWfpEngineNativeBoundaryTest {
    @Test
    fun `temporary block rejects private and IPv6 destinations and releases its session on close`() {
        val guard = WindowsEgressGuard
        for (invalid in listOf("127.0.0.1", "10.0.0.1", "2606:4700:4700::1111")) {
            assertThrows(IllegalArgumentException::class.java) { guard.differentialBlockSpec(invalid) }
        }
        val api = FakeApi()
        val spec = guard.differentialBlockSpec("149.154.175.50")
        val address = spec.conditions.single { it.type == 0x100 }.value.pointer!!
        assertEquals(0x959AAF32.toInt(), address.getInt(0L))
        assertEquals(-1, address.getInt(4L))
        val engine = WindowsEgressGuard.WfpEngine(dynamicSession = true, api = api)
        guard.installTemporaryFilter(spec, engine).use {
            assertEquals(spec.key.toString(), it.filterKey)
            assertEquals(WindowsEgressGuard.FWP_ACTION_BLOCK, api.addedFilter!!.action.type)
            assertEquals(3, api.addedFilter!!.numFilterConditions)
            assertFalse(api.calls.contains("FwpmEngineClose0"))
        }
        assertEquals("FwpmEngineClose0", api.calls.last())
    }

    @Test
    fun `temporary filter installation preserves the native error when session close fails`() {
        for (closeStatus in listOf(0, 5)) {
            val api = FakeApi().apply {
                failFilterAddAt = 1
                statuses["FwpmEngineClose0"] = closeStatus
            }
            val engine = WindowsEgressGuard.WfpEngine(dynamicSession = true, api = api)
            val failure = assertThrows(WindowsEgressGuardException::class.java) {
                WindowsEgressGuard.installTemporaryFilter(filterSpec(), engine)
            }
            assertTrue(failure.message.orEmpty().contains("FwpmFilterAdd0"))
            assertEquals(listOf("FwpmTransactionAbort0", "FwpmEngineClose0"), api.calls.takeLast(2))
            if (closeStatus == 0) {
                assertTrue(failure.suppressed.isEmpty())
            } else {
                assertTrue(failure.suppressed.single().message.orEmpty().contains("FwpmEngineClose0"))
            }
        }
    }

    @Test
    fun `opens transactions deletes absent filters and closes through fake native api`() {
        val api = FakeApi()
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            engine.transaction { api.calls += "body" }
            engine.deleteFilters(listOf(WindowsEgressGuard.Guid.from(markerFilterKey)))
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

    @Test
    fun `commit failure aborts and reports abort failure as suppressed`() {
        val api = FakeApi().also {
            it.statuses["FwpmTransactionCommit0"] = 7
            it.statuses["FwpmTransactionAbort0"] = 8
        }
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            val failure = assertThrows(WindowsEgressGuardException::class.java) {
                engine.transaction { }
            }
            assertTrue(failure.message!!.contains("FwpmTransactionCommit0"))
            assertEquals(1, failure.suppressed.size)
            assertTrue(failure.suppressed.single().message!!.contains("transaction abort failed"))
        }
        assertTrue(api.calls.contains("FwpmTransactionAbort0"))
    }

    @Test
    fun `adds filters and aborts partially added batch on native error`() {
        val spec = filterSpec()
        val api = FakeApi()
        WindowsEgressGuard.WfpEngine(api = api).use { engine -> engine.addFilters(listOf(spec)) }
        assertEquals(1, api.calls.count { it == "FwpmFilterAdd0" })
        assertTrue(api.calls.contains("FwpmTransactionCommit0"))
        assertEquals(WindowsEgressGuard.FWP_ACTION_BLOCK, api.addedFilter!!.action.type)

        val partialApi = FakeApi().also { it.failFilterAddAt = 2 }
        WindowsEgressGuard.WfpEngine(api = partialApi).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) {
                engine.addFilters(listOf(spec, filterSpec()))
            }
        }
        assertEquals(2, partialApi.calls.count { it == "FwpmFilterAdd0" })
        assertTrue(partialApi.calls.contains("FwpmTransactionAbort0"))
        assertFalse(partialApi.calls.contains("FwpmTransactionCommit0"))
    }

    @Test
    fun `deletes persistent filters after ownership checks and deduplicates keys`() {
        val key = WindowsEgressGuard.Guid.from(markerFilterKey)
        val api = FakeApi().also { it.filterRecords[markerFilterKey] = ownedFilter(markerFilterKey) }
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            engine.deleteFilters(listOf(key, key))
        }
        assertEquals(1, api.calls.count { it == "FwpmFilterGetByKey0" })
        assertEquals(1, api.calls.count { it == "FwpmFilterDeleteByKey0" })
        assertTrue(api.calls.contains("FwpmTransactionCommit0"))
    }

    @Test
    fun `replacement checks ownership and swaps filters in one transaction`() {
        val api = markerApi()
        val replacement = filterSpec()
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            engine.replaceGuardFilters(listOf(replacement), emptyList())
        }
        assertEquals(
            listOf(
                "FwpmEngineOpen0", "FwpmTransactionBegin0", "FwpmFilterGetByKey0", "FwpmFreeMemory0",
                "FwpmFilterGetByKey0", "FwpmFreeMemory0",
                "FwpmFilterDeleteByKey0", "FwpmFilterAdd0", "FwpmTransactionCommit0", "FwpmEngineClose0",
            ),
            api.calls,
        )
    }

    @Test
    fun `replacement aborts when old filter is missing or new filter cannot be added`() {
        for (missing in listOf(true, false)) {
            val api = (if (missing) FakeApi() else markerApi()).also {
                if (!missing) {
                    it.failFilterAddAt = 1
                }
            }
            WindowsEgressGuard.WfpEngine(api = api).use { engine ->
                assertThrows(WindowsEgressGuardException::class.java) {
                    engine.replaceGuardFilters(listOf(filterSpec()), emptyList())
                }
            }
            assertTrue("FwpmTransactionAbort0" in api.calls)
            assertFalse("FwpmTransactionCommit0" in api.calls)
            if (missing) assertFalse("FwpmFilterDeleteByKey0" in api.calls)
        }
    }

    @Test
    fun `guard replacement reads recovery metadata inside the same transaction`() {
        val api = markerApi()
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            engine.replaceGuardFilters(listOf(filterSpec()), emptyList())
        }
        assertTrue(api.calls.indexOf("FwpmTransactionBegin0") < api.calls.indexOf("FwpmFilterGetByKey0"))
        assertTrue(api.calls.indexOf("FwpmFilterDeleteByKey0") < api.calls.indexOf("FwpmFilterAdd0"))
        assertTrue(api.calls.indexOf("FwpmFilterAdd0") < api.calls.indexOf("FwpmTransactionCommit0"))
    }

    @Test
    fun `replacement records newly owned routes in the committed guard marker`() {
        val api = markerApi()
        val routes = listOf(WindowsEgressGuard.OwnedRoute("203.0.113.8/32", 7, "192.0.2.1", 49100))
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            engine.replaceGuardFilters(listOf(filterSpec()), routes)
        }
        val marker = WindowsEgressGuard.RecoveryRecord.decode(checkNotNull(api.addedDescription))
        assertEquals(routes, marker.routes)
        assertEquals(listOf(markerFilterKey), marker.filterKeys)
        assertTrue(api.calls.indexOf("FwpmFilterAdd0") < api.calls.indexOf("FwpmTransactionCommit0"))
    }

    @Test
    fun `replacement leaves all filters untouched when a recorded filter belongs to another sublayer`() {
        val otherFilterId = UUID.randomUUID()
        val record = WindowsEgressGuard.RecoveryRecord(
            UUID.randomUUID(), listOf(markerFilterKey, otherFilterId.toString()), emptyList(),
        )
        val description = WindowsEgressGuard.RECOVERY_PREFIX + record.encode()
        val memory = Memory((description.length + 1L) * com.sun.jna.Native.WCHAR_SIZE)
        memory.setWideString(0, description)
        val api = markerApi().also {
            it.markerDescription = memory
            it.filterRecords[markerFilterKey] = ownedFilter(markerFilterKey).apply {
                displayData.description = memory
                write()
            }
            it.filterRecords[otherFilterId.toString()] = ownedFilter(otherFilterId.toString()).apply {
                subLayerKey = WindowsEgressGuard.Guid.from("b38c8e50-0119-4475-a0ed-df1edfd23734")
                write()
            }
        }
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) {
                engine.replaceGuardFilters(listOf(filterSpec()), emptyList())
            }
        }
        assertTrue("FwpmTransactionAbort0" in api.calls)
        assertFalse("FwpmFilterDeleteByKey0" in api.calls)
        assertFalse("FwpmFilterAdd0" in api.calls)
    }

    @Test
    fun `surfaces unexpected native filter statuses`() {
        val getApi = FakeApi().also { it.statuses["FwpmFilterGetByKey0"] = 5 }
        WindowsEgressGuard.WfpEngine(api = getApi).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) {
                engine.filterExists(WindowsEgressGuard.Guid.from(markerFilterKey))
            }
        }

        val deleteApi = FakeApi().also {
            it.filterRecords[markerFilterKey] = ownedFilter(markerFilterKey)
            it.statuses["FwpmFilterDeleteByKey0"] = 6
        }
        WindowsEgressGuard.WfpEngine(api = deleteApi).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) {
                engine.deleteFilters(listOf(WindowsEgressGuard.Guid.from(markerFilterKey)))
            }
        }
        assertTrue(deleteApi.calls.contains("FwpmTransactionAbort0"))
    }

    @Test
    fun `enumerates provider filters and destroys enum handle on success and error`() {
        val api = FakeApi().also { it.enumCount = 1 }
        WindowsEgressGuard.WfpEngine(api = api).use { engine -> assertTrue(engine.hasProviderFilters()) }
        assertTrue(api.calls.contains("FwpmFilterDestroyEnumHandle0"))
        assertTrue(api.calls.contains("FwpmFreeMemory0"))

        val enumError = FakeApi().also { it.statuses["FwpmFilterEnum0"] = 5 }
        WindowsEgressGuard.WfpEngine(api = enumError).use { engine ->
            assertThrows(WindowsEgressGuardException::class.java) { engine.hasProviderFilters() }
        }
        assertTrue(enumError.calls.contains("FwpmFilterDestroyEnumHandle0"))
    }

    @Test
    fun `native success with absent handles or records cannot be treated as proof of ownership`() {
        val noHandle = FakeApi().apply { statuses["FwpmEngineOpen0"] = 0 }
        val openFailure = assertThrows(WindowsEgressGuardException::class.java) {
            WindowsEgressGuard.WfpEngine(api = noHandle)
        }
        assertTrue(openFailure.message.orEmpty().contains("empty engine handle"))
        val api = FakeApi().apply { statuses["FwpmFilterGetByKey0"] = 0 }
        val key = WindowsEgressGuard.Guid.from(markerFilterKey)
        WindowsEgressGuard.WfpEngine(api = api).use { engine ->
            val lookups = listOf<() -> Unit>(
                { engine.providerExists() },
                { engine.sublayerExists() },
                { engine.filterExists(key) },
                { engine.readMarker() },
                { engine.deleteFilters(listOf(key)) },
            )
            for (lookup in lookups) {
                val failure = assertThrows(WindowsEgressGuardException::class.java) { lookup() }
                assertTrue(failure.message.orEmpty().contains("empty"), failure.message)
            }
        }
        assertFalse("FwpmFreeMemory0" in api.calls)
        assertFalse("FwpmTransactionBegin0" in api.calls)
        assertFalse("FwpmFilterDeleteByKey0" in api.calls)
    }

    @Test
    fun `access errors on provider lookups propagate and a failed engine close remains retryable`() {
        val api = FakeApi().apply {
            statuses["FwpmProviderGetByKey0"] = 5
            statuses["FwpmSubLayerGetByKey0"] = 5
            statuses["FwpmEngineClose0"] = 5
        }
        val engine = WindowsEgressGuard.WfpEngine(api = api)
        val provider = assertThrows(WindowsEgressGuardException::class.java) { engine.providerExists() }
        val sublayer = assertThrows(WindowsEgressGuardException::class.java) { engine.sublayerExists() }
        val close = assertThrows(WindowsEgressGuardException::class.java) { engine.close() }
        assertEquals("FwpmProviderGetByKey0 failed with WFP status 0x5", provider.message)
        assertEquals("FwpmSubLayerGetByKey0 failed with WFP status 0x5", sublayer.message)
        assertEquals("FwpmEngineClose0 failed with WFP status 0x5", close.message)
        api.statuses.remove("FwpmEngineClose0")
        engine.close()
        engine.close()
        assertEquals(2, api.calls.count { it == "FwpmEngineClose0" })
    }

    @ParameterizedTest(name = "dynamic={0}, scoped provider={1}, failure={2}")
    @MethodSource("transactionCases")
    fun `filter batch publication and teardown isolate failed native transactions`(
        dynamicSession: Boolean,
        scoped: Boolean,
        failure: String,
    ) {
        val api = FakeApi()
        val engine = WindowsEgressGuard.WfpEngine(dynamicSession = dynamicSession, api = api)
        val spec = filterSpec()
        val layer = WindowsEgressGuard.Guid.from(markerFilterKey)
        val owner = WindowsEgressGuard.TestFlowFilterLease(engine, spec.key.toString())
        fun install() {
            if (scoped) {
                engine.addFilters(listOf(spec), provider = null, subLayer = layer)
            } else {
                engine.addFilters(listOf(spec))
            }
        }

        try {
            if (failure != "none") {
                api.statuses[failure] = 5
                val error = assertThrows(WindowsEgressGuardException::class.java) { install() }
                assertTrue(error.message.orEmpty().contains(failure))
                assertEquals(failure != "FwpmTransactionBegin0", "FwpmTransactionAbort0" in api.calls)
                assertFalse("FwpmEngineClose0" in api.calls)
                api.statuses.clear()
            }
            install()
            val filter = requireNotNull(api.addedFilter)
            assertEquals(spec.key.toString(), owner.filterKey)
            assertEquals(scoped, filter.providerKey == null)
            assertEquals(scoped, filter.subLayerKey.toString() == layer.toString())
            assertEquals("FwpmTransactionCommit0", api.calls.last())
            assertEquals(dynamicSession, api.dynamicSession)
        } finally {
            owner.close()
        }
        owner.close()
        assertEquals(1, api.calls.count { it == "FwpmEngineClose0" })
    }

    private class FakeApi : WindowsEgressGuard.WfpNativeApi {
        val calls = mutableListOf<String>()
        val statuses = mutableMapOf<String, Int>()
        val filterRecords = mutableMapOf<String, WindowsEgressGuard.WfpFilter>()
        var addedFilter: WindowsEgressGuard.WfpFilter? = null
        var failFilterAddAt: Int? = null
        var enumCount = 0
        var dynamicSession = false
        private val enumFilters = Memory(1)
        var markerDescription: Memory? = null
        var addedDescription: String? = null

        override fun fwpm(name: String, vararg args: Any?): Int {
            calls += name
            if (name == "FwpmEngineOpen0" && statuses[name] == null) {
                dynamicSession = args[3] != null
                (args.last() as Memory).setPointer(0, Pointer.createConstant(0x1234))
            }
            when (name) {
                "FwpmFilterAdd0" -> {
                    addedFilter = WindowsEgressGuard.WfpFilter(args[1] as Pointer).also { it.read() }
                    addedDescription = addedFilter?.displayData?.description?.let { pointer ->
                        val size = (0 until 32768).first { pointer.getShort(it * 2L).toInt() == 0 }
                        pointer.getByteArray(0, size * 2).toString(Charsets.UTF_16LE)
                    }
                    if (failFilterAddAt == calls.count { it == name }) return 5
                }
                "FwpmFilterGetByKey0" -> {
                    val key = WindowsEgressGuard.Guid(args[1] as Pointer).also { it.read() }.toString()
                    val record = filterRecords[key]
                    if (record != null) (args[2] as Memory).setPointer(0, record.pointer)
                }
                "FwpmFilterCreateEnumHandle0" -> (args[2] as Memory).setPointer(0, Pointer.createConstant(0x2345))
                "FwpmFilterEnum0" -> {
                    (args[3] as Memory).setPointer(0, if (enumCount > 0) enumFilters else null)
                    (args[4] as Memory).setInt(0, enumCount)
                }
            }
            return statuses[name] ?: when (name) {
                "FwpmFilterGetByKey0" -> {
                    val key = WindowsEgressGuard.Guid(args[1] as Pointer).also { it.read() }.toString()
                    if (filterRecords.containsKey(key)) 0 else 0x80320003.toInt()
                }
                "FwpmFilterDeleteByKey0" -> 0x80320003.toInt()
                else -> 0
            }
        }

        override fun fwpmVoid(name: String, vararg args: Any?) {
            calls += name
        }
    }

    private companion object {
        fun markerApi(): FakeApi {
            val record = WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), listOf(markerFilterKey), emptyList())
            val description = WindowsEgressGuard.RECOVERY_PREFIX + record.encode()
            val memory = Memory((description.length + 1L) * com.sun.jna.Native.WCHAR_SIZE)
            memory.setWideString(0, description)
            return FakeApi().also {
                it.markerDescription = memory
                it.filterRecords[markerFilterKey] = ownedFilter(markerFilterKey).apply {
                    displayData.description = memory
                    write()
                }
                it.statuses["FwpmFilterDeleteByKey0"] = 0
            }
        }

        @JvmStatic
        fun transactionCases() = listOf(false, true).flatMap { dynamicSession ->
            listOf(false, true).flatMap { scoped ->
                listOf("none", "FwpmTransactionBegin0", "FwpmFilterAdd0", "FwpmTransactionCommit0").map {
                    Arguments.of(dynamicSession, scoped, it)
                }
            }
        }

        val markerFilterKey = WindowsEgressGuard.markerFilterId.toString()

        fun filterSpec() = WindowsEgressGuard.FilterSpec(
            UUID.randomUUID(),
            WindowsEgressGuard.Guid.NULL,
            "fake WFP filter",
            WindowsEgressGuard.FWP_ACTION_BLOCK,
            1,
            1,
            1,
            emptyList(),
        )

        fun ownedFilter(key: String) = WindowsEgressGuard.WfpFilter().apply {
            filterKey = WindowsEgressGuard.Guid.from(key)
            providerKey = WindowsEgressGuard.Guid.from("57a74d0b-7835-4d4e-8d45-747a7dbb6d91").pointer
            subLayerKey = WindowsEgressGuard.Guid.from("78f469e2-e566-42ee-9f1a-6bc72d5d09bb")
            flags = 1
            write()
        }
    }
}
