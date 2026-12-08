package ru.ozero.desktop.engines.linux

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLinuxTrafficSamplerTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `sample reports session-relative byte totals from owned linux tunnels`() {
        val statistics = directory.resolve("ozero-sbox/statistics")
        Files.createDirectories(statistics)
        writeCounters(statistics, received = 4096L, sent = 2048L)

        val sampler = DesktopLinuxTrafficSampler(directory)
        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 4600L, sent = 2500L)
        assertEquals(DesktopLinuxTrafficSample(504L, 452L), sampler.sample(1L, "ozero-sbox"))
    }

    @Test
    fun `sample rejects unrelated malformed or missing interfaces`() {
        val statistics = directory.resolve("ozero/statistics")
        Files.createDirectories(statistics)
        Files.writeString(statistics.resolve("rx_bytes"), "-1\n")
        Files.writeString(statistics.resolve("tx_bytes"), "2048\n")

        val sampler = DesktopLinuxTrafficSampler(directory)
        assertNull(sampler.sample(1L, "eth0"))
        assertNull(sampler.sample(1L, "../etc/passwd"))
        assertNull(sampler.sample(1L, "ozero"))
        assertNull(sampler.sample(1L, "ozero-sbox"))
    }

    @Test
    fun `new session resets totals even when linux interface counters continue`() {
        val statistics = directory.resolve("ozero/statistics")
        Files.createDirectories(statistics)
        writeCounters(statistics, received = 500L, sent = 700L)
        val sampler = DesktopLinuxTrafficSampler(directory)

        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero"))
        writeCounters(statistics, received = 550L, sent = 760L)
        assertEquals(DesktopLinuxTrafficSample(50L, 60L), sampler.sample(1L, "ozero"))
        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(2L, "ozero"))
        writeCounters(statistics, received = 580L, sent = 800L)
        assertEquals(DesktopLinuxTrafficSample(30L, 40L), sampler.sample(2L, "ozero"))
    }

    @Test
    fun `counter rollback and disappearance reset raw baseline without negative or stale deltas`() {
        val statistics = directory.resolve("ozero-sbox/statistics")
        Files.createDirectories(statistics)
        writeCounters(statistics, received = 100L, sent = 200L)
        val sampler = DesktopLinuxTrafficSampler(directory)

        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 140L, sent = 250L)
        assertEquals(DesktopLinuxTrafficSample(40L, 50L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 10L, sent = 20L)
        assertEquals(DesktopLinuxTrafficSample(40L, 50L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 13L, sent = 27L)
        assertEquals(DesktopLinuxTrafficSample(43L, 57L), sampler.sample(1L, "ozero-sbox"))

        Files.delete(statistics.resolve("rx_bytes"))
        assertNull(sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 2L, sent = 3L)
        assertEquals(DesktopLinuxTrafficSample(43L, 57L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 7L, sent = 11L)
        assertEquals(DesktopLinuxTrafficSample(48L, 65L), sampler.sample(1L, "ozero-sbox"))
    }

    private fun writeCounters(statistics: Path, received: Long, sent: Long) {
        Files.writeString(statistics.resolve("rx_bytes"), "$received\n")
        Files.writeString(statistics.resolve("tx_bytes"), "$sent\n")
    }
}
