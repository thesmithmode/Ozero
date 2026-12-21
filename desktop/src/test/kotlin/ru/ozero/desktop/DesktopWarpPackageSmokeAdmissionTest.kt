package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopWarpPackageSmokeAdmissionTest {
    @Test
    fun `closed runtime reports not started without inventing a diagnostic`() {
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ -> error("closed connection must not start") },
        )
        assertTrue(connection.stopAndClose())
        val stages = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), stages::add, connection)
        }
        assertTrue("package:warp-installed-result-NOT_STARTED" in stages)
        assertTrue("package:warp-installed-failure-NONE" in stages)
        assertEquals("package:warp-installed-cleanup-verified", stages.last())
    }

    @Test
    fun `unowned interface identity fails smoke and closes the returned session`() {
        var closes = 0
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    AutoCloseable { closes++ }, "foreign0", listOf("198.51.100.1"),
                )
            },
        )
        val stages = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), stages::add, connection)
        }
        assertEquals(1, closes)
        assertTrue("package:warp-installed-result-FAILED_CLEANUP_COMPLETE" in stages)
        assertTrue("package:warp-installed-failure-ILLEGAL_ARGUMENT" in stages)
        assertEquals("package:warp-installed-cleanup-verified", stages.last())
    }

    private fun profile(): DesktopWarpProfile {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        check(parsed is DesktopWarpProfileResult.Parsed)
        return parsed.profile
    }
}
