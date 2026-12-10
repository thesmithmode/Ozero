package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopWarpPackageSmokeTest {
    @Test
    fun `Linux package smoke validates generated IPv4 profile and contains stage reporter failures`() = runBlocking {
        val stages = mutableListOf<String>()

        DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(linux = true) { stage ->
            stages += stage
            if (stage == "package:warp-profile-verified") {
                error("A diagnostic stage callback must not interrupt package validation")
            }
        }

        assertEquals(
            listOf(
                "package:warp-registration-verified",
                "package:warp-profile-verified",
                "package:warp-egress-plan-verified",
            ),
            stages,
        )
    }
}
