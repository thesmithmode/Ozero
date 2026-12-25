package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WindowsTunTrafficSamplerTest {
    @Test
    fun `samples only owned adapters and accumulates deltas within a session`() {
        var raw = WindowsInterfaceCounters(10, 7, 1_000, 500)
        var reads = 0
        val sampler = WindowsTunTrafficSampler(
            isWindowsHost = { true },
            readCounters = { alias ->
                assertEquals("ozero-sbox", alias)
                reads++
                raw
            },
        )

        assertEquals(WindowsInterfaceTrafficSample(0, 0), sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(10, 7, 1_050, 520)
        assertEquals(WindowsInterfaceTrafficSample(50, 20), sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(10, 7, 1_090, 530)
        assertEquals(WindowsInterfaceTrafficSample(90, 30), sampler.sample(1, "ozero-sbox"))
        assertEquals(WindowsInterfaceTrafficSample(0, 0), sampler.sample(2, "ozero-sbox"))
        assertEquals(4, reads)
        assertNull(sampler.sample(2, "Ethernet"))
        assertEquals(4, reads)
    }

    @Test
    fun `adapter identity changes rebase while retaining previously measured traffic`() {
        var raw = WindowsInterfaceCounters(10, 7, 1_000, 500)
        val sampler = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { raw })
        sampler.sample(1, "ozero-sbox")
        raw = WindowsInterfaceCounters(10, 7, 1_100, 550)
        assertEquals(WindowsInterfaceTrafficSample(100, 50), sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(11, 8, 3_000, 2_000)
        assertEquals(WindowsInterfaceTrafficSample(100, 50), sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(11, 8, 3_025, 2_011)
        assertEquals(WindowsInterfaceTrafficSample(125, 61), sampler.sample(1, "ozero-sbox"))
        assertEquals(WindowsInterfaceTrafficSample(0, 0), sampler.sample(2, "ozero-sbox"))
    }

    @Test
    fun `a reset in one counter does not discard the other direction`() {
        var raw = WindowsInterfaceCounters(10, 7, 1_000, 500)
        val sampler = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { raw })
        sampler.sample(1, "ozero-sbox")
        raw = WindowsInterfaceCounters(10, 7, 10, 550)
        assertEquals(WindowsInterfaceTrafficSample(0, 50), sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(10, 7, 20, 5)
        assertEquals(WindowsInterfaceTrafficSample(10, 50), sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(10, 7, 30, 8)
        assertEquals(WindowsInterfaceTrafficSample(20, 53), sampler.sample(1, "ozero-sbox"))
    }

    @Test
    fun `unavailable reading preserves verified totals but rebases the next sample`() {
        var raw: WindowsInterfaceCounters? = WindowsInterfaceCounters(10, 7, 1_000, 500)
        val sampler = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { raw })
        sampler.sample(1, "ozero-sbox")
        raw = WindowsInterfaceCounters(10, 7, 1_100, 550)
        assertEquals(WindowsInterfaceTrafficSample(100, 50), sampler.sample(1, "ozero-sbox"))
        raw = null
        assertNull(sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(10, 7, 9_000, 8_000)
        assertEquals(WindowsInterfaceTrafficSample(100, 50), sampler.sample(1, "ozero-sbox"))
        raw = WindowsInterfaceCounters(10, 7, 9_020, 8_010)
        assertEquals(WindowsInterfaceTrafficSample(120, 60), sampler.sample(1, "ozero-sbox"))
    }

    @Test
    fun `missing interfaces and counters remain unavailable`() {
        val unavailable = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { null })
        assertNull(unavailable.sample(1, "ozero-fptn"))
        val nonWindows = WindowsTunTrafficSampler(isWindowsHost = { false })
        assertNull(nonWindows.sample(1, "ozero-sbox"))
    }
}
