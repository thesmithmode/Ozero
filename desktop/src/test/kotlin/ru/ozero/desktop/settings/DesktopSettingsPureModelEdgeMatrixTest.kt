package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopSettingsPureModelEdgeMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `diagnostic recorder propagates a log path write failure`() {
        val logPath = directory.resolve("desktop.log")
        Files.createDirectory(logPath)
        val failure = IllegalStateException("startup failed")

        val recordedFailure = assertThrows(IOException::class.java) {
            DesktopConnectionDiagnostics.recordFailure(
                DesktopLogStore(logPath),
                "WARP",
                "Connect failed",
                failure,
            )
        }

        assertEquals("Desktop log path is not a regular file", recordedFailure.message)
        assertTrue(Files.isDirectory(logPath))
    }

    @Test
    fun `GFVPN catalog ids remain unique for stable server selection`() {
        val options = desktopGfVpnServerOptions()
        val ids = options.map(DesktopGfVpnServerOption::id)

        assertEquals(ids.size, ids.toSet().size)
        assertTrue(options.all { it.label == "${it.catalogGroup} • ${it.id}" })
    }

    @Test
    fun `warp profile names reject C1 controls while accepting printable Unicode`() {
        val unsafe = listOf("name\u007fhidden", "name\u0085hidden", "name\u009fhidden")
        unsafe.forEach { assertFalse(isSafeDesktopWarpProfileName(it), it) }
        assertTrue(isSafeDesktopWarpProfileName("東京 • 🌐"))
    }

    @Test
    fun `profile slot string representation keeps the parsed profile redacted`() {
        val privateKey = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        val profile = when (
            val result = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = $privateKey
                Address = 10.64.0.2/32
                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = 198.51.100.1:2408
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> result.profile
            else -> error("Test profile must parse")
        }
        val slot = DesktopWarpProfileSlot(name = "Primary", profile = profile)

        assertTrue(slot.toString().contains("profile=DesktopWarpProfile(redacted)"))
        assertFalse(slot.toString().contains(privateKey))
    }
}
