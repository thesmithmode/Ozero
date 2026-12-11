package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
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
