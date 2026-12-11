package ru.ozero.desktop.engines.warp

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopWarpTrafficSamplerMatrixTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `sample accepts zero and maximum signed long counters`() {
        val sampler = DesktopWarpTrafficSampler(root)
        writeCounters("ozero000000000", "0", Long.MAX_VALUE.toString())
        writeCounters("ozeroabcdef012", Long.MAX_VALUE.toString(), "0")

        assertEquals(
            DesktopWarpTrafficSample(receivedBytes = 0, sentBytes = Long.MAX_VALUE),
            sampler.sample("ozero000000000"),
        )
        assertEquals(
            DesktopWarpTrafficSample(receivedBytes = Long.MAX_VALUE, sentBytes = 0),
            sampler.sample("ozeroabcdef012"),
        )
    }

    @Test
    fun `sample rejects every malformed counter and incomplete interface record`() {
        val sampler = DesktopWarpTrafficSampler(root)
        val invalidValues = listOf(
            "",
            " ",
            "-1",
            "+1",
            "1x",
            "9223372036854775808",
            "0".repeat(32) + "1",
        )

        invalidValues.forEachIndexed { index, invalid ->
            val name = "ozero${index.toString(16).padStart(9, '0')}"
            writeCounters(name, invalid, "1")
            assertNull(sampler.sample(name), "RX counter should reject '$invalid'")
            writeCounters(name, "1", invalid)
            assertNull(sampler.sample(name), "TX counter should reject '$invalid'")
        }

        val missingRx = root.resolve("ozero000000099/statistics")
        Files.createDirectories(missingRx)
        Files.writeString(missingRx.resolve("tx_bytes"), "1")
        assertNull(sampler.sample("ozero000000099"))

        val missingTx = root.resolve("ozero000000098/statistics")
        Files.createDirectories(missingTx)
        Files.writeString(missingTx.resolve("rx_bytes"), "1")
        assertNull(sampler.sample("ozero000000098"))
        assertNull(sampler.sample("ozero000000097"))
    }

    @Test
    fun `sample enforces exact lowercase interface name shape before path lookup`() {
        val sampler = DesktopWarpTrafficSampler(root)
        val invalidNames = listOf(
            "ozeroabcdef01",
            "ozeroabcdef0",
            "ozeroABCDEF012",
            "Ozeroabcdef012",
            "ozeroabcdef0123",
            "../ozeroabcdef012",
            "ozero../../etc",
            "ozero123456789/path",
            "",
        )
        invalidNames.forEach { assertNull(sampler.sample(it), "Unexpected interface name: $it") }
    }

    private fun writeCounters(name: String, received: String, sent: String) {
        val statistics = root.resolve(name).resolve("statistics")
        Files.createDirectories(statistics)
        Files.writeString(statistics.resolve("rx_bytes"), received)
        Files.writeString(statistics.resolve("tx_bytes"), sent)
    }
}
