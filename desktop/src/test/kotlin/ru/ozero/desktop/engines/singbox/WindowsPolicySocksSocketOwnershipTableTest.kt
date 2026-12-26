package ru.ozero.desktop.engines.singbox

import com.sun.jna.Memory
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsPolicySocksSocketOwnershipTableTest {
    @Test
    fun `reciprocal established rows must have exact unique owners`() {
        val table = Memory(4 + 3 * 24L).apply { clear() }
        table.setInt(0, 2)
        row(table, 0, 10001, 10002, 123)
        row(table, 1, 10002, 10001, 456)
        fun matches() = WindowsPolicySocksSocketOwnership.matchesTcpTable(table, table.size().toInt(), 10001, 123, 10002, 456)
        assertTrue(matches())
        table.setInt(4 + 24L + 20, 999)
        assertFalse(matches())
        row(table, 1, 10002, 10001, 456)
        table.setInt(0, 3)
        row(table, 2, 10001, 10002, 123)
        assertFalse(matches())
        table.setInt(0, 4)
        assertFalse(matches())
    }

    private fun row(table: Memory, index: Int, local: Int, remote: Int, pid: Int) {
        val offset = 4 + index * 24L
        table.setInt(offset, 5)
        table.setInt(offset + 4, 0x0100007f)
        table.setInt(offset + 8, java.lang.Short.reverseBytes(local.toShort()).toInt() and 0xffff)
        table.setInt(offset + 12, 0x0100007f)
        table.setInt(offset + 16, java.lang.Short.reverseBytes(remote.toShort()).toInt() and 0xffff)
        table.setInt(offset + 20, pid)
    }
}
