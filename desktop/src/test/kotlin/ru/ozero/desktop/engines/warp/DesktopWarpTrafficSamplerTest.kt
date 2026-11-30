package ru.ozero.desktop.engines.warp

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopWarpTrafficSamplerTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `sample reads interface byte counters`() {
        val statistics = directory.resolve("ozero123456789/statistics")
        Files.createDirectories(statistics)
        Files.writeString(statistics.resolve("rx_bytes"), "4096\n")
        Files.writeString(statistics.resolve("tx_bytes"), "2048\n")

        val sample = DesktopWarpTrafficSampler(directory).sample("ozero123456789")

        assertEquals(DesktopWarpTrafficSample(receivedBytes = 2048, sentBytes = 4096), sample)
    }

    @Test
    fun `sample rejects malformed counters and unexpected interfaces`() {
        val statistics = directory.resolve("ozero123456789/statistics")
        Files.createDirectories(statistics)
        Files.writeString(statistics.resolve("rx_bytes"), "-1\n")
        Files.writeString(statistics.resolve("tx_bytes"), "2048\n")

        assertNull(DesktopWarpTrafficSampler(directory).sample("ozero123456789"))
        assertNull(DesktopWarpTrafficSampler(directory).sample("../etc/passwd"))
    }
}
