package ru.ozero.desktop.vpn.windows

import com.sun.jna.FunctionMapper
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.WString
import com.sun.jna.platform.win32.IPHlpAPI
import com.sun.jna.ptr.LongByReference
import com.sun.jna.win32.StdCallLibrary

internal data class WindowsInterfaceTrafficSample(val receivedBytes: Long, val sentBytes: Long)

internal data class WindowsInterfaceCounters(
    val interfaceLuid: Long,
    val interfaceIndex: Int,
    val inOctets: Long,
    val outOctets: Long,
)

/** Reads counters only for Ozero's own live tunnel adapters. */
internal class WindowsTunTrafficSampler(
    private val isWindowsHost: () -> Boolean = {
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    },
    private val readCounters: (String) -> WindowsInterfaceCounters? = WindowsIpHelperCounters::read,
) {
    private var activeSessionId: Long? = null
    private var activeInterfaceName: String? = null
    private var previous: WindowsInterfaceCounters? = null
    private var receivedBytes = 0L
    private var sentBytes = 0L

    @Synchronized
    fun sample(sessionId: Long, interfaceName: String): WindowsInterfaceTrafficSample? {
        require(sessionId > 0L) { "Invalid Windows traffic session identifier" }
        if (!isWindowsHost() || interfaceName !in OWN_TUNNEL_INTERFACES) {
            previous = null
            return null
        }
        val counters = readCounters(interfaceName)
        if (counters == null || !validCounters(counters)) {
            // An unavailable read may hide a replacement or counter reset.
            // Resume with a fresh baseline instead of counting unknown traffic.
            previous = null
            return null
        }
        val identityChanged = previous?.let {
            it.interfaceLuid != counters.interfaceLuid || it.interfaceIndex != counters.interfaceIndex
        } ?: false
        if (activeSessionId != sessionId || activeInterfaceName != interfaceName) {
            activeSessionId = sessionId
            activeInterfaceName = interfaceName
            previous = null
            receivedBytes = 0L
            sentBytes = 0L
        } else if (identityChanged) {
            // A replaced adapter starts a new baseline within the same recorded
            // session; retain traffic already observed on the previous adapter.
            previous = null
        }
        previous?.let { last ->
            if (counters.inOctets >= last.inOctets) {
                receivedBytes = safeAdd(receivedBytes, counters.inOctets - last.inOctets)
            }
            if (counters.outOctets >= last.outOctets) {
                sentBytes = safeAdd(sentBytes, counters.outOctets - last.outOctets)
            }
        }
        previous = counters
        return WindowsInterfaceTrafficSample(receivedBytes, sentBytes)
    }

    @Synchronized
    fun reset() {
        activeSessionId = null
        activeInterfaceName = null
        previous = null
        receivedBytes = 0L
        sentBytes = 0L
    }

    private fun validCounters(counters: WindowsInterfaceCounters): Boolean =
        validIdentity(counters) && counters.inOctets >= 0L && counters.outOctets >= 0L

    private fun validIdentity(counters: WindowsInterfaceCounters): Boolean =
        counters.interfaceLuid > 0L && counters.interfaceIndex > 0

    private fun safeAdd(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private companion object {
        val OWN_TUNNEL_INTERFACES = setOf("ozero-sbox", "ozero-fptn", "OzeroUrnet")
    }
}

internal object WindowsIpHelperCounters {
    private interface AliasToLuidApi : StdCallLibrary {
        fun convertInterfaceAliasToLuid(interfaceAlias: WString, interfaceLuid: LongByReference): Int
    }

    private val aliasApi: AliasToLuidApi by lazy {
        val mapper = FunctionMapper { _, method ->
            if (method.name == "convertInterfaceAliasToLuid") "ConvertInterfaceAliasToLuid" else method.name
        }
        Native.load("iphlpapi", AliasToLuidApi::class.java, mapOf(Library.OPTION_FUNCTION_MAPPER to mapper))
    }

    fun read(interfaceAlias: String): WindowsInterfaceCounters? {
        return try {
            val luidRef = LongByReference()
            val api = IPHlpAPI.INSTANCE
            if (aliasApi.convertInterfaceAliasToLuid(WString(interfaceAlias), luidRef) != 0) return null
            val expectedLuid = luidRef.value.toLong()
            val row = IPHlpAPI.MIB_IF_ROW2().apply {
                InterfaceLuid = expectedLuid
            }
            if (api.GetIfEntry2(row) != 0) return null
            row.read()
            val actualAlias = String(row.Alias).trimEnd('\u0000')
            if (row.InterfaceLuid != expectedLuid || !actualAlias.equals(interfaceAlias, ignoreCase = true)) return null
            WindowsInterfaceCounters(
                interfaceLuid = row.InterfaceLuid,
                interfaceIndex = row.InterfaceIndex,
                inOctets = row.InOctets,
                outOctets = row.OutOctets,
            )
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }
}
