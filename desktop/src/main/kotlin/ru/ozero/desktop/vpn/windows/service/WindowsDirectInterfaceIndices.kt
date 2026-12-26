package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.io.IOException
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

/** Maps IPv4 and IPv6 indices using the same native IP_ADAPTER_ADDRESSES record. */
internal object WindowsDirectInterfaceIndices {
    fun ipv6ForIpv4(index: Int): Int {
        require(index > 0)
        val call = WindowsSystemLibraries.iphlpapi.getFunction("GetAdaptersAddresses", Function.ALT_CONVENTION)
        var size = 15 * 1024
        repeat(3) {
            val length = IntByReference(size)
            Memory(size.toLong()).use { memory ->
                val result = call.invokeInt(arrayOf(0, 0x0f, Pointer.NULL, memory, length))
                if (result == 0) return findIpv6Index(memory, index)
                if (result != 111 || length.value <= size || length.value > MAX_BUFFER_BYTES) {
                    throw IOException("Physical adapter indices are unavailable")
                }
            }
            size = length.value
        }
        throw IOException("Physical adapter indices changed during lookup")
    }

    internal fun findIpv6Index(memory: Memory, ipv4Index: Int): Int {
        val base = Pointer.nativeValue(memory)
        val end = base + memory.size()
        val seen = mutableSetOf<Long>()
        var cursor: Pointer? = memory
        var found: Int? = null
        while (cursor != null && Pointer.nativeValue(cursor) != 0L) {
            val location = Pointer.nativeValue(cursor)
            require(location >= base && location <= end - MIN_RECORD_BYTES && seen.add(location)) {
                "Physical adapter index table is invalid"
            }
            val length = cursor.getInt(0)
            require(length >= MIN_RECORD_BYTES && length.toLong() <= end - location) {
                "Physical adapter index record is invalid"
            }
            if (cursor.getInt(4) == ipv4Index) {
                require(found == null) { "Physical adapter index is ambiguous" }
                found = cursor.getInt(IPV6_INDEX_OFFSET)
            }
            cursor = cursor.getPointer(8)
        }
        return found?.takeIf { it > 0 } ?: throw IOException("Physical adapter has no IPv6 interface index")
    }

    private const val MAX_BUFFER_BYTES = 4 * 1024 * 1024
    private const val MIN_RECORD_BYTES = 112
    private const val IPV6_INDEX_OFFSET = 108L
}
