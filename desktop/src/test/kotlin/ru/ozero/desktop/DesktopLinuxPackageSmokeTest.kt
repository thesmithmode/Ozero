package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient

class DesktopLinuxPackageSmokeTest {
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
            if (previousOsName == null) System.clearProperty("os.name")
            else System.setProperty("os.name", previousOsName)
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
                brokerClientFactory = { helperPath, processLauncher, diagnosticLogger ->
                    val uid = (Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number)
                        .toLong()
                    LinuxHelperSessionBrokerClient(
                        launchBroker = {
                            processLauncher(listOf("/usr/bin/pkexec", helperPath.toString(), "session"))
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
        val diagnostic = DesktopLinuxPackageSmoke.failureDiagnostic(
            IllegalStateException("token=smoke-private-value"),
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
        assertTrue(diagnostic.contains("DesktopLinuxPackageSmokeTest"))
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
