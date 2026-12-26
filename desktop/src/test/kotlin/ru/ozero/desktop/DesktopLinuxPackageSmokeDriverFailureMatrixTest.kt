package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

class DesktopLinuxPackageSmokeDriverFailureMatrixTest {
    @Test
    fun `installed helper callback failures stop at their stage and always close the driver`() {
        val scenarios = listOf(
            Scenario("unknown-stop", "unknown-stop"),
            Scenario("unknown-launch-check", "unknown-launch-check"),
            Scenario("first-start", "start-1"),
            Scenario("second-start", "start-2"),
            Scenario("pending-cancel", "cancel"),
            Scenario("launch-count", "launch-count"),
            Scenario("invalid-request", "invalid-request"),
            Scenario("routes-request", "routes-request"),
            Scenario("authorization-cleanup", "authorization-cleanup"),
            Scenario("pkexec-cancellation", "pkexec-cancellation"),
            Scenario("driver-close", "close"),
        )

        scenarios.forEach { scenario ->
            val directory = Files.createTempDirectory("ozero-driver-matrix-${scenario.name}-")
            val failure = IllegalStateException("${scenario.name}-failure")
            val driver = FakeDriver(scenario.failureAt, failure)
            try {
                appendDiagnostics(DesktopLogStore(directory.resolve("desktop.log")))

                val thrown = runCatching {
                    DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                        DesktopLogStore(directory.resolve("desktop.log")),
                        driver,
                        1000,
                        Path.of("/fake/helper"),
                        warpReadinessSmoke = {},
                    )
                }.exceptionOrNull()

                assertSame(failure, thrown, scenario.name)
                assertTrue(driver.closed, "${scenario.name} must close the installed helper driver")
                assertTrue(scenario.failureAt in driver.calls, "${scenario.name} must reach its injected failure")
                assertEquals("close", driver.calls.last(), scenario.name)
                assertTrue(
                    driver.issuedTokens.all { token -> token.all { it == 0.toByte() } },
                    "${scenario.name} must erase every issued readiness token",
                )
            } finally {
                directory.toFile().deleteRecursively()
            }
        }
    }

    @Test
    fun `warp readiness callback runs only after driver cleanup and propagates its failure`() {
        val directory = Files.createTempDirectory("ozero-driver-warp-matrix-")
        val store = DesktopLogStore(directory.resolve("desktop.log"))
        appendDiagnostics(store)
        val driver = FakeDriver()
        val failure = IllegalArgumentException("warp-readiness-failure")
        try {
            val thrown = runCatching {
                DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                    store,
                    driver,
                    1000,
                    Path.of("/fake/helper"),
                    warpReadinessSmoke = {
                        assertTrue(driver.closed)
                        throw failure
                    },
                )
            }.exceptionOrNull()

            assertSame(failure, thrown)
            assertTrue(driver.closed)
            assertEquals("close", driver.calls.last())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun appendDiagnostics(store: DesktopLogStore) {
        val requestId = "12345678-1234-1234-1234-123456789abc"
        store.append(
            DesktopLogStore.Level.ERROR,
            "Linux helper broker",
            "Remote helper request requestId=$requestId failed: HelperError: Request mode is unsupported",
        )
        store.append(
            DesktopLogStore.Level.ERROR,
            "Linux helper broker",
            "at ozero.helper.validate_session_start_payload(ozero-net-helper:5521)",
        )
        store.append(
            DesktopLogStore.Level.ERROR,
            "Linux helper broker",
            "Route plan schema is invalid; validate_routes_request",
        )
    }

    private data class Scenario(
        val name: String,
        val failureAt: String,
    )

    private class FakeDriver(
        private val failureAt: String? = null,
        private val failure: Throwable? = null,
    ) : DesktopLinuxPackageSmoke.InstalledHelperSmokeDriver {
        val calls = mutableListOf<String>()
        var closed = false
        private var starts = 0
        private var stops = 0
        val issuedTokens = mutableListOf<ByteArray>()

        override fun stop(leaseId: String) {
            calls += if (stops++ < 2) "unknown-stop" else "lease-stop"
            failIf("unknown-stop")
        }

        override fun verifyUnknownStopDidNotLaunch() {
            calls += "unknown-launch-check"
            failIf("unknown-launch-check")
        }

        override fun start(leaseId: String, payload: JSONObject, timeoutMillis: Long): LinuxHelperSessionLease {
            calls += "start-${++starts}"
            failIf("start-$starts")
            val token = if (failureAt == "start-2") ByteArray(32) { 1 }.also(issuedTokens::add) else null
            return LinuxHelperSessionLease(
                leaseId,
                LinuxHelperReady(ready = "READY $starts", pid = starts.toLong(), token = token),
                CompletableFuture(),
            ) {}
        }

        override fun cancelPendingSmokeStart(uid: Long): Boolean {
            calls += "cancel"
            failIf("cancel")
            return true
        }

        override fun verifySingleProductionLaunch(helperPath: Path) {
            calls += "launch-count"
            failIf("launch-count")
        }

        override fun startInvalidRequest(leaseId: String): Throwable {
            calls += "invalid-request"
            failIf("invalid-request")
            return IllegalArgumentException("rejected request")
        }

        override fun startInvalidRoutesRequest() {
            calls += "routes-request"
            failIf("routes-request")
        }

        override fun verifyAuthorizationCleanup(uid: Long) {
            calls += "authorization-cleanup"
            failIf("authorization-cleanup")
        }

        override fun verifyPkexecCancellation(helperPath: Path, uid: Long) {
            calls += "pkexec-cancellation"
            failIf("pkexec-cancellation")
        }

        override fun close() {
            calls += "close"
            closed = true
            failIf("close")
        }

        private fun failIf(stage: String) {
            if (failureAt == stage) throw requireNotNull(failure)
        }
    }
}
