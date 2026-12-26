package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDirectInterfaceIndicesTest {
    @Test
    fun `IPv6 socket index comes from the same adapter record as the guarded IPv4 index`() {
        val records = Memory(256).apply { clear() }
        val second = records.share(128)
        records.setInt(0, 112)
        records.setInt(4, 42)
        records.setPointer(8, second)
        records.setInt(108, 77)
        second.setInt(0, 112)
        second.setInt(4, 43)
        second.setPointer(8, Pointer.NULL)
        second.setInt(108, 78)
        assertEquals(77, WindowsDirectInterfaceIndices.findIpv6Index(records, 42))
        assertEquals(78, WindowsDirectInterfaceIndices.findIpv6Index(records, 43))
        second.setInt(4, 42)
        assertThrows(IllegalArgumentException::class.java) { WindowsDirectInterfaceIndices.findIpv6Index(records, 42) }
        second.setInt(4, 43)
        second.setPointer(8, records)
        assertThrows(IllegalArgumentException::class.java) { WindowsDirectInterfaceIndices.findIpv6Index(records, 42) }
        second.setPointer(8, Pointer.NULL)
        records.setInt(108, 0)
        assertThrows(java.io.IOException::class.java) { WindowsDirectInterfaceIndices.findIpv6Index(records, 42) }
    }
}
