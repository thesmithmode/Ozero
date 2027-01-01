package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsTrafficSessionBoundaryTest {
    @Test
    fun `counter reset followed by saturation never wraps the displayed total`() {
        var counters = WindowsInterfaceCounters(1, 7, 0L, 10L)
        val sampler = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { counters })
        fun sample() = sampler.sample(1L, "ozero-sbox")
        assertEquals(WindowsInterfaceTrafficSample(0, 0), sample())
        counters = counters.copy(inOctets = Long.MAX_VALUE - 2, outOctets = 20)
        assertEquals(WindowsInterfaceTrafficSample(Long.MAX_VALUE - 2, 10), sample())
        counters = counters.copy(inOctets = 0L, outOctets = 23)
        assertEquals(WindowsInterfaceTrafficSample(Long.MAX_VALUE - 2, 13), sample())
        counters = counters.copy(inOctets = 4L, outOctets = 25)
        assertEquals(WindowsInterfaceTrafficSample(Long.MAX_VALUE, 15), sample())
        counters = counters.copy(inOctets = 7L, outOctets = 28)
        assertEquals(WindowsInterfaceTrafficSample(Long.MAX_VALUE, 18), sample())
        sampler.reset()
        assertEquals(WindowsInterfaceTrafficSample(0, 0), sample())
    }

    @Test
    fun `invalid rows cancel only the sampling interval and interface change starts a new total`() {
        val initial = WindowsInterfaceCounters(1, 7, 12, 15)
        var counters = initial
        val sampler = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { counters })
        fun current() = sampler.sample(1, "ozero-sbox")
        assertThrows(IllegalArgumentException::class.java) { sampler.sample(0, "ozero-sbox") }
        assertEquals(WindowsInterfaceTrafficSample(0, 0), current())
        counters = initial.copy(inOctets = 15, outOctets = 24)
        assertEquals(WindowsInterfaceTrafficSample(3, 9), current())
        val invalid = listOf(
            initial.copy(interfaceLuid = 0), initial.copy(interfaceIndex = 0),
            initial.copy(inOctets = -1), initial.copy(outOctets = -1),
        )
        for (broken in invalid) {
            counters = broken
            assertNull(current())
            counters = initial.copy(inOctets = 10_000, outOctets = 20_000)
            assertEquals(WindowsInterfaceTrafficSample(3, 9), current())
        }
        counters = counters.copy(interfaceIndex = 8, inOctets = 30_000, outOctets = 40_000)
        assertEquals(WindowsInterfaceTrafficSample(3, 9), current())
        assertEquals(WindowsInterfaceTrafficSample(0, 0), sampler.sample(1, "OzeroUrnet"))
    }
}
