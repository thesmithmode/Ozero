package ru.ozero.desktop

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

class DesktopLinuxPackageSmokeCleanupFailureTest {
    @Test
    fun `helper shutdown failure preserves the original startup diagnostic and clears issued credentials`(
        @TempDir directory: Path,
    ) {
        for (sameFailure in listOf(false, true)) {
            val startFailure = IllegalStateException("Second lease failed")
            val closeFailure = if (sameFailure) startFailure else IllegalStateException("Broker cleanup failed")
            val token = ByteArray(32) { 1 }
            var starts = 0
            var closes = 0
            val driver = object : DesktopLinuxPackageSmoke.InstalledHelperSmokeDriver {
                override fun stop(leaseId: String) = Unit
                override fun verifyUnknownStopDidNotLaunch() = Unit
                override fun start(leaseId: String, payload: JSONObject, timeoutMillis: Long): LinuxHelperSessionLease {
                    if (++starts == 2) throw startFailure
                    return LinuxHelperSessionLease(
                        leaseId,
                        LinuxHelperReady(port = 1081, token = token),
                        CompletableFuture(),
                    ) {}
                }
                override fun cancelPendingSmokeStart(uid: Long) = error("Unexpected cancellation")
                override fun verifySingleProductionLaunch(helperPath: Path) = error("Unexpected launch check")
                override fun startInvalidRequest(leaseId: String) = error("Unexpected invalid request")
                override fun startInvalidRoutesRequest() = error("Unexpected routes request")
                override fun verifyAuthorizationCleanup(uid: Long) = error("Unexpected authorization")
                override fun verifyPkexecCancellation(helperPath: Path, uid: Long) = error("Unexpected pkexec")
                override fun close() {
                    closes++
                    throw closeFailure
                }
            }

            val thrown = assertThrows(IllegalStateException::class.java) {
                DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                    DesktopLogStore(directory.resolve("desktop.log")),
                    driver,
                    1000L,
                    directory.resolve("helper"),
                ) { error("Readiness must not start") }
            }

            assertSame(startFailure, thrown)
            assertEquals(if (sameFailure) emptyList() else listOf(closeFailure), thrown.suppressed.toList())
            assertEquals(1, closes)
            assertTrue(token.all { it == 0.toByte() })
        }
    }
}
