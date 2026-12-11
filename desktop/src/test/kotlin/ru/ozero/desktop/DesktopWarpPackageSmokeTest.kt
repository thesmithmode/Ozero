package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class DesktopWarpPackageSmokeTest {
    @Test
    fun `diagnostic codes cover startup outcomes and failure classes`() {
        assertEquals(
            listOf("ACTIVE", "CANCELLED", "FAILED_CLEANUP_COMPLETE", "FAILED_CLEANUP_PENDING", "NOT_STARTED"),
            listOf(
                DesktopWarpConnection.StartupAttemptResult.Active,
                DesktopWarpConnection.StartupAttemptResult.Cancelled,
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                DesktopWarpConnection.StartupAttemptResult.NotStarted,
            ).map { result -> DesktopWarpPackageSmoke.run { result.stageCode() } },
        )

        val failures = listOf(
            null to "NONE",
            RouteConfigurationException("route") to "ROUTE_CONFIGURATION",
            SecurityException("security") to "SECURITY",
            IllegalArgumentException("argument") to "ILLEGAL_ARGUMENT",
            IllegalStateException("state") to "ILLEGAL_STATE",
            IOException("io") to "IO",
            UnsupportedOperationException("unsupported") to "UNSUPPORTED",
            LinkageError("native") to "NATIVE_LINKAGE",
            RuntimeException("other") to "OTHER",
        )
        failures.forEach { (failure, expected) ->
            assertEquals(expected, DesktopWarpPackageSmoke.safeFailureKind(failure))
        }
    }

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
