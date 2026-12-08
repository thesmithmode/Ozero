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
    fun `sample reads rx and tx counters only from owned linux tunnels`() {
        val statistics = directory.resolve("ozero-sbox/statistics")
        Files.createDirectories(statistics)
        Files.writeString(statistics.resolve("rx_bytes"), "4096\n")
        Files.writeString(statistics.resolve("tx_bytes"), "2048\n")

        assertEquals(
            DesktopLinuxTrafficSample(receivedBytes = 4096, sentBytes = 2048),
            DesktopLinuxTrafficSampler(directory).sample("ozero-sbox"),
        )
    }

    @Test
    fun `sample rejects unrelated malformed or missing interfaces`() {
        val statistics = directory.resolve("ozero/statistics")
        Files.createDirectories(statistics)
        Files.writeString(statistics.resolve("rx_bytes"), "-1\n")
        Files.writeString(statistics.resolve("tx_bytes"), "2048\n")

        val sampler = DesktopLinuxTrafficSampler(directory)
        assertNull(sampler.sample("eth0"))
        assertNull(sampler.sample("../etc/passwd"))
        assertNull(sampler.sample("ozero"))
        assertNull(sampler.sample("ozero-sbox"))
    }
}
