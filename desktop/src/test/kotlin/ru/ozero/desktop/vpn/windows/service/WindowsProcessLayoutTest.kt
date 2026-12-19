package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsProcessLayoutTest {
    @Test
    fun `Win32 structures match Windows SDK offsets on both architectures`() {
        with(WindowsProcessLayout(4)) {
            assertEquals(12L, securitySize)
            assertEquals(4L, descriptorOffset)
            assertEquals(8L, inheritOffset)
            assertEquals(112L, jobLimitsSize)
            assertEquals(68L, startupSize)
            assertEquals(44L, flagsOffset)
            assertEquals(56L, stdinOffset)
        }
        with(WindowsProcessLayout(8)) {
            assertEquals(24L, securitySize)
            assertEquals(8L, descriptorOffset)
            assertEquals(16L, inheritOffset)
            assertEquals(144L, jobLimitsSize)
            assertEquals(104L, startupSize)
            assertEquals(60L, flagsOffset)
            assertEquals(80L, stdinOffset)
        }
        assertThrows(IllegalArgumentException::class.java) { WindowsProcessLayout(16) }
    }
}
