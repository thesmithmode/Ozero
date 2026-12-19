package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.vpn.windows.service.DefinitiveWindowsBrokerStopRejection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopPackageSmokeInjectedRouteMatrixTest {
    @Test
    fun `Windows WARP smoke route path uses the injected runtime and always releases its lease`() {
        val profile = DesktopWarpProfile.parse(generatedProfile)
        check(profile is DesktopWarpProfileResult.Parsed)
        val isolatedProfile = profile.profile.withConfig(
            profile.profile.config.copy(peerEndpoint = "198.51.100.1:2408"),
        )
        val stages = mutableListOf<String>()
        val reportStage: (String) -> Unit = { stage -> stages += stage }

        DesktopWarpPackageSmoke.verifyWindowsConnectionRoutePlan(isolatedProfile, reportStage)

        assertEquals(
            listOf(
                "package:warp-synthetic-connect-started",
                "package:warp-synthetic-session-verified",
                "package:warp-synthetic-cleanup-attempt-1-started",
                "package:warp-synthetic-cleanup-attempt-1-succeeded",
                "package:warp-synthetic-cleanup-verified",
            ),
            stages,
        )
    }

    private fun verifyRuntime(
        stages: MutableList<String>,
        outcome: StartupOutcome,
        configuration: String = generatedProfile,
    ) {
        val profile = DesktopWarpProfile.parse(configuration)
        check(profile is DesktopWarpProfileResult.Parsed)
        DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ -> outcome }).use { connection ->
            DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile.profile, stages::add, connection)
        }
    }

    private fun started(close: () -> Unit) =
        StartupOutcome.Started(AutoCloseable(close), "ozeroWarp1", listOf("198.51.100.1"))

    @Test
    fun `definitive stop rejection triggers a single retry after egress verification`() {
        val stages = mutableListOf<String>()
        var attempts = 0
        val lease = started {
            if (++attempts == 1) throw IllegalStateException(DefinitiveWindowsBrokerStopRejection())
        }
        verifyRuntime(stages, lease)
        assertEquals(2, attempts)
        assertTrue("package:warp-installed-egress-verified" in stages)
        assertTrue("package:warp-installed-cleanup-attempt-1-failed" in stages)
        assertTrue("package:warp-installed-cleanup-attempt-2-succeeded" in stages)
        assertEquals("package:warp-installed-cleanup-verified", stages.last())
    }

    @Test
    fun `ambiguous stop and repeated definitive rejection fail the package check`() {
        for (definitive in listOf(false, true)) {
            val stages = mutableListOf<String>()
            var attempts = 0
            val lease = started {
                if (++attempts <= (if (definitive) 2 else 1)) {
                    if (definitive) throw IllegalStateException(DefinitiveWindowsBrokerStopRejection())
                    error("unknown stop status")
                }
            }
            val failure = assertThrows(IllegalStateException::class.java) { verifyRuntime(stages, lease) }
            assertTrue(failure.message.orEmpty().contains("could not clean up"))
            assertEquals(definitive, "package:warp-installed-cleanup-attempt-2-failed" in stages)
            assertTrue("package:warp-installed-cleanup-verified" !in stages)
        }
    }

    @Test
    fun `rejected runtime reports only the safe failure kind and releases pending resources`() {
        val stages = mutableListOf<String>()
        var closes = 0
        val outcome = StartupOutcome.Failed(SecurityException("sensitive"), AutoCloseable { closes++ })
        assertThrows(IllegalStateException::class.java) { verifyRuntime(stages, outcome) }
        assertEquals(1, closes)
        assertTrue("package:warp-installed-failure-SECURITY" in stages)
        assertTrue(stages.none { "sensitive" in it })
    }

    @Test
    fun `wrong IPv4 address fails verification but the session is closed`() {
        val stages = mutableListOf<String>()
        var closes = 0
        val config = generatedProfile.replace("10.64.0.2", "10.64.0.3")
        val failure = assertThrows(IllegalStateException::class.java) {
            verifyRuntime(stages, started { closes++ }, config)
        }
        assertTrue(failure.message.orEmpty().contains("did not preserve"))
        assertEquals(1, closes)
    }

    private companion object {
        val generatedProfile = """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
        """.trimIndent()
    }
}
