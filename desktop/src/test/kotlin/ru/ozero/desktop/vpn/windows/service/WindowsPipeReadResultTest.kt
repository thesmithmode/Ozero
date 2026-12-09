package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsPipeReadResultTest {
    @Test
    fun `broken pipe and no data are treated as client disconnect eof`() {
        assertEquals(0, WindowsPipeReadResult.byteCount(false, 0, 109))
        assertEquals(0, WindowsPipeReadResult.byteCount(false, 0, 232))
    }

    @Test
    fun `successful read preserves the byte count`() {
        assertEquals(12, WindowsPipeReadResult.byteCount(true, 12, 0))
    }

    @Test
    fun `other read errors remain failures`() {
        assertThrows(IllegalStateException::class.java) {
            WindowsPipeReadResult.byteCount(false, 0, 5)
        }
    }
}
