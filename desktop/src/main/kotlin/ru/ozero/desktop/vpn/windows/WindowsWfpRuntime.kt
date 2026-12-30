package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.lang.ref.Reference
import java.util.UUID
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.RPC_C_AUTHN_WINNT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_E_FILTER_NOT_FOUND
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_E_PROVIDER_NOT_FOUND
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_E_SUBLAYER_NOT_FOUND
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWPM_PROVIDER_FLAG_PERSISTENT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWPM_SUBLAYER_FLAG_PERSISTENT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWPM_FILTER_FLAG_PERSISTENT
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWPM_SESSION_FLAG_DYNAMIC
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.providerKey
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.subLayerKey
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.markerFilterKey
import ru.ozero.desktop.vpn.windows.WindowsWfpNativeMemory.displayData
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.filterStructure
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.attachRecoveryMarker
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FilterSpec
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.RecoveryRecord
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.OwnedRoute
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.Guid
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpSession
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpProvider
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpSublayer
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpFilter
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.FilterEnumTemplate

internal object WindowsWfpRuntime {
    internal class WfpEngine(
        dynamicSession: Boolean = false,
        internal val api: WfpNativeApi = JnaWfpApi(),
    ) : AutoCloseable {
        val handle: Pointer
        private var closed = false

        init {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val sessionDisplay = if (dynamicSession) {
                displayData("Ozero socket underlay", "Socket-scoped physical underlay flow")
            } else {
                null
            }
            val session = sessionDisplay?.let { display ->
                WfpSession().also {
                    it.sessionKey = Guid.from(UUID.randomUUID())
                    it.displayData = display.value
                    it.flags = FWPM_SESSION_FLAG_DYNAMIC
                    it.write()
                }
            }
            val status = api.fwpm(
                "FwpmEngineOpen0",
                null,
                RPC_C_AUTHN_WINNT,
                null,
                session?.pointer,
                output,
            )
            Reference.reachabilityFence(sessionDisplay)
            Reference.reachabilityFence(session)
            check("FwpmEngineOpen0", status)
            handle = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("FwpmEngineOpen0 returned an empty engine handle")
        }

        fun providerExists(): Boolean {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmProviderGetByKey0", handle, providerKey.pointer, output)
            if (status == 0) {
                val pointer = output.getPointer(0L)
                    ?: throw WindowsEgressGuardException("WFP returned an empty provider record")
                try {
                    val provider = WfpProvider(pointer).also { it.read() }
                    if (provider.providerKey.toString() != providerKey.toString() ||
                        (provider.flags and FWPM_PROVIDER_FLAG_PERSISTENT) == 0
                    ) {
                        throw WindowsEgressGuardException(
                            "Existing Ozero WFP provider is not persistent or has an invalid key",
                        )
                    }
                } finally {
                    free(pointer)
                }
                return true
            }
            if (Integer.toUnsignedLong(status) == FWP_E_PROVIDER_NOT_FOUND) return false
            check("FwpmProviderGetByKey0", status)
            return false
        }

        fun sublayerExists(): Boolean {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmSubLayerGetByKey0", handle, subLayerKey.pointer, output)
            if (status == 0) {
                val pointer = output.getPointer(0L)
                    ?: throw WindowsEgressGuardException("WFP returned an empty sublayer record")
                try {
                    val sublayer = WfpSublayer(pointer).also { it.read() }
                    val actualProvider = sublayer.providerKey?.let { Guid(it).also { guid -> guid.read() }.toString() }
                    val wrongIdentity = sublayer.subLayerKey.toString() != subLayerKey.toString() ||
                        actualProvider != providerKey.toString()
                    if (wrongIdentity ||
                        (sublayer.flags and FWPM_SUBLAYER_FLAG_PERSISTENT) == 0 ||
                        (sublayer.weight.toInt() and 0xFFFF) != 0xFFFF
                    ) {
                        throw WindowsEgressGuardException(
                            "Existing Ozero WFP sublayer has incompatible ownership or priority",
                        )
                    }
                } finally {
                    free(pointer)
                }
                return true
            }
            if (Integer.toUnsignedLong(status) == FWP_E_SUBLAYER_NOT_FOUND) return false
            check("FwpmSubLayerGetByKey0", status)
            return false
        }

        fun addFilters(
            specs: List<FilterSpec>,
            provider: Guid? = providerKey,
            subLayer: Guid = subLayerKey,
        ) {
            transaction {
                specs.forEach { spec ->
                    val (filter, retained) = filterStructure(spec, provider, subLayer)
                    check("FwpmFilterAdd0", api.fwpm("FwpmFilterAdd0", handle, filter.pointer, null, null))
                    Reference.reachabilityFence(retained)
                    Reference.reachabilityFence(filter)
                }
            }
        }

        fun deleteFilters(keys: List<Guid>) {
            require(keys.isNotEmpty() && keys.size <= WindowsEgressGuardLimits.MAX_FILTERS) {
                "Invalid WFP recovery filter key count"
            }
            val uniqueKeys = keys.distinctBy { it.toString() }
            uniqueKeys.forEach { requireOwnedFilter(it) }
            transaction {
                uniqueKeys.forEach { key ->
                    val status = api.fwpm("FwpmFilterDeleteByKey0", handle, key.pointer)
                    if (status != 0 && Integer.toUnsignedLong(status) != FWP_E_FILTER_NOT_FOUND) {
                        check("FwpmFilterDeleteByKey0", status)
                    }
                }
            }
        }

        /** Replace the owned persistent guard without exposing an unprotected interval. */
        fun replaceGuardFilters(filters: List<FilterSpec>, routes: List<OwnedRoute>?) {
            transaction {
                val record = readMarker() ?: throw WindowsEgressGuardException("Windows WFP recovery marker is missing")
                val keys = record.filterKeys.map { Guid.from(it) }
                require(keys.isNotEmpty() && keys.size <= WindowsEgressGuardLimits.MAX_FILTERS)
                require(keys.distinctBy { it.toString() }.size == keys.size)
                require(filters.isNotEmpty() && filters.size <= WindowsEgressGuardLimits.MAX_FILTERS)
                val nextKeys = filters.dropLast(1).map { it.key.toString() } + markerFilterKey.toString()
                val next = RecoveryRecord(record.owner, nextKeys, routes ?: record.routes)
                replaceFiltersInTransaction(keys, attachRecoveryMarker(filters, next.encode()))
            }
        }

        private fun replaceFiltersInTransaction(keys: List<Guid>, replacements: List<FilterSpec>) {
            keys.forEach { requireOwnedFilter(it, requirePresent = true) }
            keys.forEach { key ->
                check("FwpmFilterDeleteByKey0", api.fwpm("FwpmFilterDeleteByKey0", handle, key.pointer))
            }
            replacements.forEach { spec ->
                val (filter, retained) = filterStructure(spec, providerKey, subLayerKey)
                check("FwpmFilterAdd0", api.fwpm("FwpmFilterAdd0", handle, filter.pointer, null, null))
                Reference.reachabilityFence(retained)
                Reference.reachabilityFence(filter)
            }
        }

        fun filterExists(key: Guid): Boolean {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmFilterGetByKey0", handle, key.pointer, output)
            if (Integer.toUnsignedLong(status) == FWP_E_FILTER_NOT_FOUND) return false
            check("FwpmFilterGetByKey0", status)
            val pointer = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP returned an empty filter record")
            free(pointer)
            return true
        }

        private fun requireOwnedFilter(key: Guid, requirePresent: Boolean = false) {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmFilterGetByKey0", handle, key.pointer, output)
            if (Integer.toUnsignedLong(status) == FWP_E_FILTER_NOT_FOUND) {
                if (requirePresent) throw WindowsEgressGuardException("Owned WFP filter disappeared before replacement")
                return
            }
            check("FwpmFilterGetByKey0", status)
            val pointer = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP returned an empty filter while verifying ownership")
            try {
                val filter = WfpFilter(pointer).also { it.read() }
                val actualProvider = filter.providerKey?.let { Guid(it).also { guid -> guid.read() }.toString() }
                val wrongIdentity = filter.filterKey.toString() != key.toString() ||
                    actualProvider != providerKey.toString()
                if (wrongIdentity ||
                    filter.subLayerKey.toString() != subLayerKey.toString() ||
                    (filter.flags and FWPM_FILTER_FLAG_PERSISTENT) == 0
                ) {
                    throw WindowsEgressGuardException("Refusing to remove a WFP filter not owned by Ozero")
                }
            } finally {
                free(pointer)
            }
        }

        fun readMarker(): RecoveryRecord? {
            val output = Memory(Native.POINTER_SIZE.toLong())
            output.clear()
            val status = api.fwpm("FwpmFilterGetByKey0", handle, markerFilterKey.pointer, output)
            if (status != 0) {
                if (Integer.toUnsignedLong(status) == FWP_E_FILTER_NOT_FOUND) return null
                check("FwpmFilterGetByKey0", status)
            }
            val nativeFilter = output.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP returned an empty recovery marker")
            try {
                val filter = WfpFilter(nativeFilter).also { it.read() }
                return decodeMarker(filter)
            } finally {
                free(nativeFilter)
            }
        }

        private fun decodeMarker(filter: WfpFilter): RecoveryRecord {
            validateMarkerOwnership(filter)
            val description = filter.displayData.description
                ?: throw WindowsEgressGuardException("WFP recovery marker has no recovery metadata")
            return RecoveryRecord.decode(description.getWideString(0L))
        }

        private fun validateMarkerOwnership(filter: WfpFilter) {
            val actualProviderKey = filter.providerKey
            if (actualProviderKey == null ||
                Guid(actualProviderKey).also { it.read() }.toString() != providerKey.toString()
            ) {
                throw WindowsEgressGuardException("WFP recovery marker is not owned by Ozero")
            }
            if (filter.subLayerKey.toString() != subLayerKey.toString()) {
                throw WindowsEgressGuardException("WFP recovery marker belongs to a different sublayer")
            }
        }

        fun hasProviderFilters(): Boolean {
            val template = FilterEnumTemplate()
            template.providerKey = providerKey.pointer
            template.layerKey = Guid.NULL
            template.enumType = 0
            template.flags = 0
            template.providerContextTemplate = null
            template.numFilterConditions = 0
            template.filterCondition = null
            template.actionMask = 0
            template.calloutKey = null
            template.write()

            val enumHandleOut = Memory(Native.POINTER_SIZE.toLong())
            enumHandleOut.clear()
            check(
                "FwpmFilterCreateEnumHandle0",
                api.fwpm("FwpmFilterCreateEnumHandle0", handle, template.pointer, enumHandleOut),
            )
            val enumHandle = enumHandleOut.getPointer(0L)
                ?: throw WindowsEgressGuardException("WFP filter enumeration returned an empty handle")
            val enumeration = AutoCloseable {
                check("FwpmFilterDestroyEnumHandle0", api.fwpm("FwpmFilterDestroyEnumHandle0", handle, enumHandle))
            }
            return enumeration.use {
                val filtersOut = Memory(Native.POINTER_SIZE.toLong())
                val countOut = Memory(java.lang.Integer.BYTES.toLong())
                filtersOut.clear()
                countOut.clear()
                check(
                    "FwpmFilterEnum0",
                    api.fwpm("FwpmFilterEnum0", handle, enumHandle, 1, filtersOut, countOut),
                )
                val allocated = filtersOut.getPointer(0L)
                try {
                    countOut.getInt(0L) > 0
                } finally {
                    free(allocated)
                }
            }
        }

        fun transaction(block: () -> Unit) {
            check("FwpmTransactionBegin0", api.fwpm("FwpmTransactionBegin0", handle, 0))
            try {
                block()
                check("FwpmTransactionCommit0", api.fwpm("FwpmTransactionCommit0", handle))
            } catch (failure: Throwable) {
                abortTransaction(failure)
                throw failure
            }
        }

        private fun abortTransaction(originalFailure: Throwable) {
            val status = try {
                api.fwpm("FwpmTransactionAbort0", handle)
            } catch (abortFailure: Throwable) {
                originalFailure.addSuppressed(abortFailure)
                return
            }
            if (status != 0) {
                originalFailure.addSuppressed(
                    WindowsEgressGuardException(
                        "WFP transaction abort failed with status 0x${Integer.toHexString(status)}",
                    ),
                )
            }
        }

        fun check(function: String, status: Int) {
            if (status != 0) {
                throw WindowsEgressGuardException(
                    "$function failed with WFP status 0x${Integer.toHexString(status)}",
                )
            }
        }

        private fun free(pointer: Pointer?) {
            if (pointer == null) return
            val pointerToPointer = Memory(Native.POINTER_SIZE.toLong())
            pointerToPointer.setPointer(0L, pointer)
            api.fwpmVoid("FwpmFreeMemory0", pointerToPointer)
        }

        override fun close() {
            if (closed) return
            val status = api.fwpm("FwpmEngineClose0", handle)
            check("FwpmEngineClose0", status)
            closed = true
        }
    }

    internal interface WfpNativeApi {
        fun fwpm(name: String, vararg args: Any?): Int
        fun fwpmVoid(name: String, vararg args: Any?)
    }

    private class JnaWfpApi : WfpNativeApi {
        private val library = try {
            NativeLibrary.getInstance("fwpuclnt")
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("Could not load fwpuclnt.dll", failure)
        }

        override fun fwpm(name: String, vararg args: Any?): Int =
            library.getFunction(name, Function.ALT_CONVENTION).invokeInt(args)

        override fun fwpmVoid(name: String, vararg args: Any?) {
            library.getFunction(name, Function.ALT_CONVENTION).invokeVoid(args)
        }
    }
}
