package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

class DesktopLinuxPackageSmokeTest {
    @Test
    fun `installed package completes the fake helper session after logging the startup failure`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val driver = FakeInstalledHelperDriver()
        val stages = mutableListOf<String>()
        DesktopLinuxPackageSmoke.run(installedPackageSmoke = true) { store ->
            stages += "startup"
            val startup = store.readRecent()
            assertTrue(startup.any { "Unhandled desktop runtime failure:" in it })
            assertTrue(startup.none { "package-smoke-secret" in it })
            appendHelperDiagnostics(store)
            DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                store,
                driver,
                1000,
                Path.of("/fake/helper"),
                warpReadinessSmoke = { log ->
                    assertTrue(log === store)
                    assertTrue(driver.closed)
                    assertTrue(driver.issuedTokens.all { bytes -> bytes.all { it == 0.toByte() } })
                    assertTrue(DesktopLinuxPackageSmoke.hasRouteValidationDiagnostic(log.readRecent()))
                    stages += "readiness"
                },
            )
            stages += "complete"
        }
        assertEquals(listOf("startup", "readiness", "complete"), stages)
        assertEquals(driver.startedLeaseIds, driver.stoppedLeaseIds)
        assertEquals(2, driver.authorizationChecks)
    }

    @Test
    fun `installed helper orchestration runs against a fake driver without launching processes`() {
        val directory = Files.createTempDirectory("ozero-helper-driver-test-")
        try {
            val store = DesktopLogStore(directory.resolve("desktop.log"))
            val requestId = "12345678-1234-1234-1234-123456789abc"
            store.append(
                DesktopLogStore.Level.ERROR,
                "Linux helper broker",
                "Remote helper request requestId=$requestId failed: HelperError: Request mode is unsupported; " +
                    "validate_session_start_payload",
            )
            store.append(
                DesktopLogStore.Level.ERROR,
                "Linux helper broker",
                "Route plan schema is invalid; validate_routes_request",
            )
            val driver = FakeInstalledHelperDriver()

            DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                store, driver, 1000, Path.of("/fake/helper"), warpReadinessSmoke = {},
            )

            assertTrue(driver.closed)
            assertEquals(2, driver.starts)
            assertEquals(1, driver.cancellations)
            assertEquals(1, driver.invalidRequests)
            assertEquals(1, driver.routesRequests)
            assertEquals(2, driver.authorizationChecks)
            assertTrue(driver.issuedTokens.isEmpty())
            assertTrue(driver.issuedTokens.all { token -> token.all { it == 0.toByte() } })
            assertEquals(2, driver.startedLeaseIds.distinct().size)
            assertEquals(2, driver.stoppedLeaseIds.distinct().size)
            assertEquals(driver.startedLeaseIds, driver.stoppedLeaseIds)
            val unknown = driver.stopRequests.first()
            val rejected = driver.rejectedLeaseIds.single()
            assertEquals(4, (driver.startedLeaseIds + unknown + rejected).distinct().size)
            assertEquals(
                listOf(unknown, unknown, driver.startedLeaseIds.first(), rejected, rejected),
                driver.stopRequests,
            )
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `installed helper orchestration closes fake driver after cancellation and diagnostic failures`() {
        val directory = Files.createTempDirectory("ozero-helper-failure-test-")
        try {
            val store = DesktopLogStore(directory.resolve("desktop.log"))
            val failure = IllegalStateException("cancel sentinel")
            val driver = FakeInstalledHelperDriver(failCancellation = failure)

            val thrown = runCatching {
                DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                    store, driver, 1000, Path.of("/fake/helper"), warpReadinessSmoke = {},
                )
            }.exceptionOrNull()

            assertEquals(failure, thrown)
            assertTrue(driver.closed)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `installed helper orchestration closes driver when persisted diagnostics expose caller identity`() {
        val directory = Files.createTempDirectory("ozero-helper-diagnostic-test-")
        try {
            val store = DesktopLogStore(directory.resolve("desktop.log"))
            val requestId = "12345678-1234-1234-1234-123456789abc"
            store.append(
                DesktopLogStore.Level.ERROR,
                "Linux helper broker",
                "Remote helper request requestId=$requestId failed: HelperError: Request mode is unsupported; " +
                    "validate_session_start_payload PKEXEC_UID=1000",
            )
            val driver = FakeInstalledHelperDriver()

            val failure = runCatching {
                DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                    store, driver, 1000, Path.of("/fake/helper"), warpReadinessSmoke = {},
                )
            }.exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertTrue(failure?.message.orEmpty().contains("exposed the smoke caller identity"))
            assertTrue(driver.closed)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `installed helper orchestration rejects malformed ready and rejected request outcomes`() {
        val scenarios = listOf(
            SmokeFailureCase("port", FakeInstalledHelperDriver(readyPort = 0)),
            SmokeFailureCase("token", FakeInstalledHelperDriver(readyTokenSize = 31)),
            SmokeFailureCase("cancel", FakeInstalledHelperDriver(cancelAccepted = false)),
            SmokeFailureCase(
                "request",
                FakeInstalledHelperDriver(invalidRequestAccepted = true),
                "invalid engine start",
            ),
        )

        scenarios.forEach { scenario ->
            val directory = Files.createTempDirectory("ozero-helper-${scenario.name}-")
            try {
                val store = helperSmokeStore(directory.resolve("desktop.log"))
                val thrown = runCatching {
                    DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
                        store, scenario.driver, 1000, Path.of("/fake/helper"), warpReadinessSmoke = {},
                    )
                }.exceptionOrNull()

                assertTrue(thrown is IllegalStateException, "${scenario.name} should fail smoke validation")
                if (scenario.messagePart != null) {
                    assertTrue(
                        thrown?.message.orEmpty().contains(scenario.messagePart),
                        "${scenario.name}: ${thrown?.message}",
                    )
                }
                assertTrue(scenario.driver.closed, "${scenario.name} should close the driver")
                assertTrue(scenario.driver.issuedTokens.all { token -> token.all { it == 0.toByte() } })
            } finally {
                directory.toFile().deleteRecursively()
            }
        }
    }

    private fun helperSmokeStore(path: Path): DesktopLogStore {
        val store = DesktopLogStore(path)
        appendHelperDiagnostics(store)
        return store
    }

    private fun appendHelperDiagnostics(store: DesktopLogStore) {
        val requestId = "12345678-1234-1234-1234-123456789abc"
        store.append(
            DesktopLogStore.Level.ERROR,
            "Linux helper broker",
            "Remote helper request requestId=$requestId failed: HelperError: Request mode is unsupported; " +
                "validate_session_start_payload",
        )
        store.append(
            DesktopLogStore.Level.ERROR,
            "Linux helper broker",
            "Route plan schema is invalid; validate_routes_request",
        )
    }

    private data class SmokeFailureCase(
        val name: String,
        val driver: FakeInstalledHelperDriver,
        val messagePart: String? = null,
    )

    private class FakeInstalledHelperDriver(
        private val failCancellation: Throwable? = null,
        private val readyPort: Int? = null,
        private val readyTokenSize: Int? = null,
        private val cancelAccepted: Boolean = true,
        private val invalidRequestAccepted: Boolean = false,
    ) : DesktopLinuxPackageSmoke.InstalledHelperSmokeDriver {
        var closed = false
        var starts = 0
        var cancellations = 0
        var invalidRequests = 0
        var routesRequests = 0
        var authorizationChecks = 0
        val issuedTokens = mutableListOf<ByteArray>()
        val startedLeaseIds = mutableListOf<String>()
        val stoppedLeaseIds = mutableListOf<String>()
        val rejectedLeaseIds = mutableListOf<String>()
        val stopRequests = mutableListOf<String>()

        override fun stop(leaseId: String) {
            stopRequests += leaseId
        }
        override fun verifyUnknownStopDidNotLaunch() = Unit
        override fun start(leaseId: String, payload: JSONObject, timeoutMillis: Long): LinuxHelperSessionLease {
            starts += 1
            startedLeaseIds += leaseId
            val token = readyTokenSize?.let { ByteArray(it) { 1 }.also(issuedTokens::add) }
            return LinuxHelperSessionLease(
                leaseId,
                LinuxHelperReady(ready = "READY $starts", pid = starts.toLong(), port = readyPort, token = token),
                CompletableFuture(),
            ) { stoppedLeaseIds += leaseId }
        }
        override fun cancelPendingSmokeStart(uid: Long): Boolean {
            cancellations += 1
            failCancellation?.let { throw it }
            return cancelAccepted
        }
        override fun verifySingleProductionLaunch(helperPath: Path) = Unit
        override fun startInvalidRequest(leaseId: String): Throwable? {
            invalidRequests += 1
            if (!invalidRequestAccepted) rejectedLeaseIds += leaseId
            return if (invalidRequestAccepted) null else IllegalArgumentException("invalid payload")
        }
        override fun startInvalidRoutesRequest() {
            routesRequests += 1
        }
        override fun verifyAuthorizationCleanup(uid: Long) {
            authorizationChecks += 1
        }
        override fun verifyPkexecCancellation(helperPath: Path, uid: Long) {
            authorizationChecks += 1
        }
        override fun close() {
            closed = true
        }
    }

    @Test
    fun `package smoke exercises production failure lifecycle and diagnostics`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

        DesktopLinuxPackageSmoke.run()
    }

    @Test
    fun `unit smoke does not invoke installed helper launcher`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        var installedHelperInvoked = false

        DesktopLinuxPackageSmoke.run(installedPackageSmoke = false) {
            installedHelperInvoked = true
        }

        assertFalse(installedHelperInvoked)
    }

    @Test
    fun `package smoke reports and rethrows installed helper callback failures`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val failure = IllegalStateException("installed-helper-sentinel")

        val thrown = runCatching {
            DesktopLinuxPackageSmoke.run(installedPackageSmoke = true) { throw failure }
        }.exceptionOrNull()

        assertEquals(failure, thrown)
    }

    @Test
    fun `package smoke rejects non Linux hosts before starting the runtime`() {
        val previousOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")

            val failure = runCatching { DesktopLinuxPackageSmoke.run() }.exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertEquals("Linux package smoke is available only on Linux", failure?.message)
        } finally {
            if (previousOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", previousOsName)
            }
        }
    }

    @Test
    fun `installed package smoke invokes helper with persisted diagnostics`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        var invocationCount = 0
        var diagnosticsPersistedBeforeHelper = false

        DesktopLinuxPackageSmoke.run(installedPackageSmoke = true) { store ->
            invocationCount += 1
            val entries = store.readRecent()
            val failureLogged = entries.any {
                it.contains("failure: java.lang.IllegalStateException")
            }
            val stackTraceLogged = entries.any {
                it.contains("at ru.ozero.desktop.DesktopLinuxPackageSmoke")
            }
            diagnosticsPersistedBeforeHelper = failureLogged && stackTraceLogged
        }

        assertEquals(1, invocationCount)
        assertTrue(diagnosticsPersistedBeforeHelper)
    }

    @Test
    fun `WARP broker readiness timeout smoke waits for readiness after authorization`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val directory = Files.createTempDirectory("ozero-warp-timeout-smoke-test-")
        try {
            DesktopLinuxPackageSmoke.verifyWarpBrokerReadinessTimeoutFinishesConnect(
                DesktopLogStore(directory.resolve("desktop.log")),
                brokerClientFactory = { _, processLauncher, diagnosticLogger ->
                    val uid = (Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number)
                        .toLong()
                    LinuxHelperSessionBrokerClient(
                        launchBroker = {
                            processLauncher(listOf("/usr/libexec/ozero/ozero-auth-agent"))
                        },
                        expectedUid = { uid },
                        startupTimeoutMillis = 100,
                        defaultRequestTimeoutMillis = 1_000,
                        shutdownTimeoutMillis = 1_000,
                        diagnosticLogger = diagnosticLogger,
                    )
                },
            )
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `installed package smoke failure diagnostic includes redacted local log and stack`() {
        val requestId = "12345678-1234-1234-1234-123456789abc"
        val frame = StackTraceElement(DesktopLinuxPackageSmokeTest::class.java.name, "run", "Smoke.kt", 27)
        val failure = IllegalStateException("token=smoke-private-value").apply {
            stackTrace = arrayOf(frame)
        }
        val diagnostic = DesktopLinuxPackageSmoke.failureDiagnostic(
            failure,
            listOf(
                "ERROR [Helper] authorization=smoke-private-value",
                "ERROR [Helper] Route table 20280 was occupied",
                "ERROR [Linux helper broker] failure: java.io.IOException: Remote helper request " +
                    "requestId=$requestId failed: HelperError: Request mode is unsupported token=smoke-private-value",
            ),
        )

        assertTrue(diagnostic.contains("IllegalStateException"))
        assertTrue(diagnostic.contains("Route table 20280 was occupied"))
        assertTrue(diagnostic.contains("Remote helper request requestId=$requestId failed"))
        assertTrue(diagnostic.contains("Request mode is unsupported token=<redacted>"))
        assertTrue(diagnostic.contains("at ru.ozero.desktop.DesktopLinuxPackageSmokeTest.run(Smoke.kt:27)"))
        assertFalse(diagnostic.contains("smoke-private-value"))
    }

    @Test
    fun `failure diagnostic handles message-less failures without local log entries`() {
        val diagnostic = DesktopLinuxPackageSmoke.failureDiagnostic(IllegalStateException(), emptyList())

        assertTrue(diagnostic.startsWith("java.lang.IllegalStateException"))
        assertTrue(diagnostic.contains("DesktopLinuxPackageSmokeTest"))
        assertFalse(diagnostic.contains("IllegalStateException: null"))
    }

    @Test
    fun `failure diagnostic retains only the newest log entries and stays bounded`() {
        val diagnostic = DesktopLinuxPackageSmoke.failureDiagnostic(
            IllegalStateException("diagnostic-sentinel"),
            (0..60).map { "entry-$it" },
        )

        assertTrue(diagnostic.length <= 6_000)
        assertTrue(diagnostic.contains("entry-60"))
        assertTrue(diagnostic.contains("entry-13"))
        assertFalse(diagnostic.contains("entry-12"))
    }

    @Test
    fun `route validation smoke waits for both the rejection and its persisted remote stack`() {
        assertFalse(
            DesktopLinuxPackageSmoke.hasRouteValidationDiagnostic(
                listOf("ERROR [Helper] Route plan schema is invalid"),
            ),
        )
        assertFalse(
            DesktopLinuxPackageSmoke.hasRouteValidationDiagnostic(
                listOf("ERROR [Helper] at ozero.helper.validate_routes_request(ozero-net-helper:577)"),
            ),
        )
        assertTrue(
            DesktopLinuxPackageSmoke.hasRouteValidationDiagnostic(
                listOf(
                    "ERROR [Helper] Route plan schema is invalid",
                    "ERROR [Helper] at ozero.helper.validate_routes_request(ozero-net-helper:577)",
                ),
            ),
        )
    }

    @Test
    fun `installed helper request diagnostic accepts null mode and requires correlated rejection`() {
        val requestId = "12345678-1234-1234-1234-123456789abc"

        assertTrue(
            DesktopLinuxPackageSmoke.hasInstalledHelperRequestDiagnostic(
                listOf(
                    "ERROR [Linux helper broker] failure: java.io.IOException: " +
                        "Remote helper request requestId=$requestId failed: HelperError: Request mode is unsupported",
                ),
            ),
        )
        assertTrue(
            DesktopLinuxPackageSmoke.hasInstalledHelperRequestDiagnostic(
                listOf(
                    "ERROR [Linux helper broker] failure: java.io.IOException: " +
                        "Remote helper request mode=singbox-tun requestId=$requestId " +
                        "failed: HelperError: Request mode is unsupported",
                ),
            ),
        )
        assertFalse(
            DesktopLinuxPackageSmoke.hasInstalledHelperRequestDiagnostic(
                listOf("ERROR [Linux helper broker] Remote helper request failed: HelperError"),
            ),
        )
        assertFalse(
            DesktopLinuxPackageSmoke.hasInstalledHelperRequestDiagnostic(
                listOf(
                    "ERROR [Linux helper broker] Remote helper request requestId=invalid " +
                        "failed: HelperError: Request mode is unsupported",
                ),
            ),
        )
    }

    @Test
    fun `installed helper request diagnostic wait requires both rejection and remote stack`() {
        val rejection =
            "ERROR [Linux helper broker] failure: java.io.IOException: Remote helper request " +
                "requestId=12345678-1234-1234-1234-123456789abc failed: " +
                "HelperError: Request mode is unsupported"
        val stack =
            "ERROR [Linux helper broker]   at " +
                "ozero.helper.validate_session_start_payload(ozero-net-helper:5521)"

        assertFalse(DesktopLinuxPackageSmoke.hasInstalledHelperRequestStackDiagnostic(listOf(rejection)))
        assertFalse(DesktopLinuxPackageSmoke.hasInstalledHelperRequestStackDiagnostic(listOf(stack)))
        assertTrue(DesktopLinuxPackageSmoke.hasInstalledHelperRequestStackDiagnostic(listOf(rejection, stack)))
    }

    @Test
    fun `installed helper diagnostic matrix rejects malformed correlation and unsupported envelope variants`() {
        val requestId = "12345678-1234-1234-1234-123456789abc"
        val rejectedRows = listOf(
            "Remote helper request mode=Singbox-tun requestId=$requestId failed: HelperError: Request mode is unsupported",
            "Remote helper request mode=bad_mode requestId=$requestId failed: HelperError: Request mode is unsupported",
            "Remote helper request mode=singbox-tun requestId=12345678-1234-1234-1234-123456789abz failed: HelperError: Request mode is unsupported",
        )
        rejectedRows.forEach { row ->
            assertFalse(
                DesktopLinuxPackageSmoke.hasInstalledHelperRequestDiagnostic(
                    listOf("ERROR [Linux helper broker] $row"),
                ),
                "Unexpectedly accepted malformed diagnostic: $row",
            )
        }

        val valid = "ERROR [Linux helper broker] failure: java.io.IOException: Remote helper request " +
            "mode=byedpi requestId=$requestId failed: HelperError: Request mode is unsupported"
        assertTrue(DesktopLinuxPackageSmoke.hasInstalledHelperRequestDiagnostic(listOf("noise", valid)))
        assertFalse(DesktopLinuxPackageSmoke.hasInstalledHelperRequestStackDiagnostic(listOf(valid)))
        assertFalse(
            DesktopLinuxPackageSmoke.hasInstalledHelperRequestStackDiagnostic(
                listOf("ERROR [Linux helper broker] at ozero.helper.validate_session_start_payload(file:1)"),
            ),
        )
    }

    @Test
    fun `authorization denied start and repeated stop never relaunch helper`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val uid = (Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number).toLong()

        DesktopLinuxPackageSmoke.verifyAuthorizationDeniedStopDoesNotRelaunchHelper(uid)
    }

    @Test
    fun `authorization timeout and repeated stop never relaunch helper`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val uid = (Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number).toLong()

        DesktopLinuxPackageSmoke.verifyAuthorizationTimeoutStopDoesNotRelaunchHelper(uid)
    }

    @Test
    fun `authorization cancellation before readiness terminates the installed broker without relaunch`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val uid = (Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number).toLong()

        DesktopLinuxPackageSmoke.verifyAuthorizationCancellationBeforeReadinessDoesNotRelaunchHelper(uid)
    }
}
