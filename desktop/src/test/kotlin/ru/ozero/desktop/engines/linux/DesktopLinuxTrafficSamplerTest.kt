package ru.ozero.desktop.engines.linux

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
        Files.delete(statistics.resolve("tx_bytes"))
        assertNull(sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 2L, sent = 3L)
        assertEquals(DesktopLinuxTrafficSample(48L, 65L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(statistics, received = 5L, sent = 8L)
        assertEquals(DesktopLinuxTrafficSample(51L, 70L), sampler.sample(1L, "ozero-sbox"))
    }

    @Test
    fun `invalid session identifiers fail before interface inspection`() {
        val sampler = DesktopLinuxTrafficSampler(directory)

        assertThrows(IllegalArgumentException::class.java) { sampler.sample(0L, "eth0") }
        assertThrows(IllegalArgumentException::class.java) { sampler.sample(-1L, "ozero") }
    }

    @Test
    fun `switching owned interfaces resets raw baselines but retains session totals`() {
        val ozero = directory.resolve("ozero/statistics")
        val singbox = directory.resolve("ozero-sbox/statistics")
        Files.createDirectories(ozero)
        Files.createDirectories(singbox)
        writeCounters(ozero, received = 100L, sent = 200L)
        val sampler = DesktopLinuxTrafficSampler(directory)

        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero"))
        writeCounters(ozero, received = 120L, sent = 230L)
        assertEquals(DesktopLinuxTrafficSample(20L, 30L), sampler.sample(1L, "ozero"))
        writeCounters(singbox, received = 900L, sent = 1_000L)
        assertEquals(DesktopLinuxTrafficSample(20L, 30L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(singbox, received = 940L, sent = 1_060L)
        assertEquals(DesktopLinuxTrafficSample(60L, 90L), sampler.sample(1L, "ozero-sbox"))
        writeCounters(ozero, received = 500L, sent = 800L)
        assertEquals(DesktopLinuxTrafficSample(60L, 90L), sampler.sample(1L, "ozero"))
        writeCounters(ozero, received = 510L, sent = 820L)
        assertEquals(DesktopLinuxTrafficSample(70L, 110L), sampler.sample(1L, "ozero"))
    }

    @Test
    fun `unowned interface clears raw baseline without discarding accumulated bytes`() {
        val statistics = directory.resolve("ozero/statistics")
        Files.createDirectories(statistics)
        writeCounters(statistics, received = 100L, sent = 200L)
        val sampler = DesktopLinuxTrafficSampler(directory)

        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero"))
        writeCounters(statistics, received = 125L, sent = 240L)
        assertEquals(DesktopLinuxTrafficSample(25L, 40L), sampler.sample(1L, "ozero"))
        assertNull(sampler.sample(1L, "eth0"))
        writeCounters(statistics, received = 1_000L, sent = 2_000L)
        assertEquals(DesktopLinuxTrafficSample(25L, 40L), sampler.sample(1L, "ozero"))
        writeCounters(statistics, received = 1_005L, sent = 2_009L)
        assertEquals(DesktopLinuxTrafficSample(30L, 49L), sampler.sample(1L, "ozero"))
    }

    @Test
    fun `counter parse failures and overlong values clear the raw baseline`() {
        val statistics = directory.resolve("ozero/statistics")
        Files.createDirectories(statistics)
        writeCounters(statistics, received = 100L, sent = 200L)
        val sampler = DesktopLinuxTrafficSampler(directory)
        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero"))
        writeCounters(statistics, received = 120L, sent = 230L)
        assertEquals(DesktopLinuxTrafficSample(20L, 30L), sampler.sample(1L, "ozero"))

        val invalidValues = listOf(
            "",
            "-1",
            "+1",
            "garbage",
            "9".repeat(33),
            "0".repeat(32) + "1",
            "9223372036854775808",
        )
        invalidValues.forEach { invalid ->
            writeRawCounters(statistics, received = invalid, sent = "400")
            assertNull(sampler.sample(1L, "ozero"), "invalid RX counter: $invalid")
            writeRawCounters(statistics, received = "140", sent = invalid)
            assertNull(sampler.sample(1L, "ozero"), "invalid TX counter: $invalid")
        }

        writeRawCounters(statistics, received = " 150 ", sent = " 500 ")
        assertEquals(DesktopLinuxTrafficSample(20L, 30L), sampler.sample(1L, "ozero"))
        writeRawCounters(statistics, received = "160", sent = "515")
        assertEquals(DesktopLinuxTrafficSample(30L, 45L), sampler.sample(1L, "ozero"))
    }

    @Test
    fun `counter values at the maximum accepted text length remain parseable`() {
        val statistics = directory.resolve("ozero/statistics")
        Files.createDirectories(statistics)
        val sampler = DesktopLinuxTrafficSampler(directory)

        writeRawCounters(statistics, received = "0".repeat(32), sent = "0".repeat(32))
        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero"))
        writeRawCounters(statistics, received = "0".repeat(31) + "1", sent = "0".repeat(31) + "2")
        assertEquals(DesktopLinuxTrafficSample(1L, 2L), sampler.sample(1L, "ozero"))
    }

    @Test
    fun `byte accumulation saturates and explicit reset starts a fresh session`() {
        val statistics = directory.resolve("ozero/statistics")
        Files.createDirectories(statistics)
        writeCounters(statistics, received = 0L, sent = 0L)
        val sampler = DesktopLinuxTrafficSampler(directory)
        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero"))

        writeCounters(statistics, received = Long.MAX_VALUE, sent = Long.MAX_VALUE)
        assertEquals(DesktopLinuxTrafficSample(Long.MAX_VALUE, Long.MAX_VALUE), sampler.sample(1L, "ozero"))
        writeCounters(statistics, received = 0L, sent = 0L)
        assertEquals(DesktopLinuxTrafficSample(Long.MAX_VALUE, Long.MAX_VALUE), sampler.sample(1L, "ozero"))
        writeCounters(statistics, received = 1L, sent = 1L)
        assertEquals(DesktopLinuxTrafficSample(Long.MAX_VALUE, Long.MAX_VALUE), sampler.sample(1L, "ozero"))

        sampler.reset()
        writeCounters(statistics, received = 0L, sent = 0L)
        assertEquals(DesktopLinuxTrafficSample(0L, 0L), sampler.sample(1L, "ozero"))
        writeCounters(statistics, received = 7L, sent = 11L)
        assertEquals(DesktopLinuxTrafficSample(7L, 11L), sampler.sample(1L, "ozero"))
    }

    private fun writeCounters(statistics: Path, received: Long, sent: Long) {
        Files.writeString(statistics.resolve("rx_bytes"), "$received\n")
        Files.writeString(statistics.resolve("tx_bytes"), "$sent\n")
    }

    private fun writeRawCounters(statistics: Path, received: String, sent: String) {
        Files.writeString(statistics.resolve("rx_bytes"), received)
        Files.writeString(statistics.resolve("tx_bytes"), sent)
    }
}
