package ru.ozero.desktop

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesktopWindowsPackageSmokeOrchestrationMatrixTest {
    @TempDir
    private lateinit var temporaryDirectory: Path

    @Test
    fun `package publishes a result only after validating both observer snapshots during rollback`() {
        val route = "192.0.2.77/32"
        val validRoute = "$route|5|0.0.0.0|10|NetMgmt|Alive"
        val service = "WireGuardTunnel\$ozeroABC123456"
        val scenarios = listOf(
            ObserverRun("complete", listOf(validRoute), emptyList(), null),
            ObserverRun(
                "wrong route",
                listOf("198.51.100.1/32|5|0.0.0.0|10|NetMgmt|Alive"),
                emptyList(),
                "route snapshot",
            ),
            ObserverRun("missing route", emptyList(), emptyList(), "No active rollback route"),
            ObserverRun("wrong service", listOf(validRoute), listOf("unrelated"), "service snapshot"),
            ObserverRun("residual service", listOf(validRoute), listOf(service), "Tunnel service remained"),
        )
        for (scenario in scenarios) {
            val base = FakeDependencies(temporaryDirectory)
            val root = Files.createTempDirectory(temporaryDirectory, "observer-")
            val requests = Files.createDirectory(root.resolve("requests"))
            val responses = Files.createDirectory(root.resolve("responses"))
            val stages = mutableListOf<String>()
            val nonces = mutableSetOf<UUID>()
            val dependencies = object : DesktopWindowsPackageSmoke.Dependencies by base {
                override fun verifyWarpFailureRollback(reportStage: (String) -> Unit) {
                    fun snapshot(operation: String, value: String, rows: List<String>): List<String> =
                        DesktopWindowsPackageSmoke.requestObserverSnapshotAt(root, operation, listOf(value)) { stage ->
                            reportStage(stage)
                            if (stage.endsWith("-requested")) {
                                val request = Files.list(requests).use { paths ->
                                    paths.filter { file ->
                                        val name = file.fileName.toString().removeSuffix(".request")
                                        !Files.exists(responses.resolve("$name.response"))
                                    }.toList().single()
                                }
                                val nonce = request.fileName.toString().removeSuffix(".request")
                                Files.write(
                                    responses.resolve("$nonce.response"),
                                    listOf("OK|$nonce") + rows,
                                    Charsets.US_ASCII,
                                )
                                check(Files.readAllLines(request) == listOf(nonce, operation, value))
                                check(nonces.add(UUID.fromString(nonce)))
                            }
                        }

                    check(snapshot("ROUTES", route, scenario.routes) == listOf(validRoute)) {
                        "No active rollback route"
                    }
                    check(snapshot("SERVICES", service, scenario.services).isEmpty()) { "Tunnel service remained" }
                    base.verifyWarpFailureRollback(reportStage)
                }
            }

            val failure = runCatching {
                DesktopWindowsPackageSmoke.runWith(dependencies, stages::add)
            }.exceptionOrNull()
            val expectedQueries = if (scenario.routes == listOf(validRoute)) 2 else 1
            assertEquals(expectedQueries, nonces.size, scenario.name)
            assertEquals(expectedQueries, stages.count { it.endsWith("-requested") }, scenario.name)
            if (scenario.failure == null) {
                assertNull(failure)
                assertEquals(2, stages.count { it.endsWith("-result-validated") })
                assertEquals(listOf("warp", "health", "rollback", "hev", "write"), base.completedSteps)
                assertEquals("OZERO_WINDOWS_PACKAGE_SMOKE_OK", Files.readString(base.outputPath))
            } else {
                assertTrue(failure is IllegalStateException, scenario.name)
                assertTrue(failure?.message.orEmpty().contains(scenario.failure), scenario.name)
                assertFalse(Files.exists(base.outputPath))
                assertEquals(listOf("warp", "health"), base.completedSteps)
                assertFalse("package:warp-rollback-verified" in stages)
                assertFalse("package:hev-started" in stages)
            }
        }
    }

    private data class ObserverRun(
        val name: String,
        val routes: List<String>,
        val services: List<String>,
        val failure: String?,
    )

    @Test
    fun `successful orchestration reports each milestone and writes its marker`() {
        val dependencies = FakeDependencies(temporaryDirectory)
        val stages = mutableListOf<String>()

        DesktopWindowsPackageSmoke.runWith(dependencies, stages::add)

        assertEquals(
            listOf(
                "package:platform-verified",
                "package:unelevated-token-verified",
                "package:generated-warp-started",
                "generated-warp-verified",
                "package:warp-runtime-verified",
                "package:health-check-started",
                "package:broker-health-check-started",
                "package:broker-health-connected",
                "package:broker-health-verified",
                "package:health-verified",
                "package:warp-rollback-started",
                "rollback-verified",
                "package:warp-rollback-verified",
                "package:hev-started",
                "hev-verified",
            ),
            stages,
        )
        assertEquals(
            listOf("warp", "health", "rollback", "hev", "write"),
            dependencies.completedSteps,
        )
        assertEquals("OZERO_WINDOWS_PACKAGE_SMOKE_OK", Files.readString(dependencies.outputPath))
    }

    @Test
    fun `broker progress reporter failure does not interrupt smoke checks`() {
        val dependencies = FakeDependencies(temporaryDirectory)
        val stages = mutableListOf<String>()

        DesktopWindowsPackageSmoke.runWith(dependencies) { stage ->
            if (stage == "package:broker-health-connected") error("reporter unavailable")
            stages += stage
        }

        assertTrue("package:broker-health-connected" !in stages)
        assertTrue("package:broker-health-verified" in stages)
        assertEquals("OZERO_WINDOWS_PACKAGE_SMOKE_OK", Files.readString(dependencies.outputPath))
    }

    @Test
    fun `health failure remains primary if its diagnostic reporter fails`() {
        val base = FakeDependencies(temporaryDirectory)
        val primary = IllegalStateException("health unavailable")
        val dependencies = object : DesktopWindowsPackageSmoke.Dependencies by base {
            override fun healthCheck(requestId: UUID, reportStage: (String) -> Unit) {
                throw primary
            }
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.runWith(dependencies) { stage ->
                if (stage == "package:broker-health-check-failed") error("reporter unavailable")
            }
        }
        assertSame(primary, failure)
        assertEquals(listOf("warp"), base.completedSteps)
        assertFalse(Files.exists(base.outputPath))
    }

    @ParameterizedTest(name = "retry after {0}")
    @MethodSource("retryableFailureNames")
    fun `orchestration can be retried after a failed package check`(caseName: String) {
        val case = retryableFailures().single { it.name == caseName }
        val dependencies = FakeDependencies(temporaryDirectory).apply { failAt = case.point }

        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.runWith(dependencies)
        }

        assertEquals(case.message, failure.message)
        assertFalse(Files.exists(dependencies.outputPath))
        dependencies.failAt = null

        val stages = mutableListOf<String>()
        DesktopWindowsPackageSmoke.runWith(dependencies, stages::add)

        assertEquals(stagesThroughHev, stages)
        assertEquals("OZERO_WINDOWS_PACKAGE_SMOKE_OK", Files.readString(dependencies.outputPath))
        assertEquals(
            case.expectedSteps + listOf("warp", "health", "rollback", "hev", "write"),
            dependencies.completedSteps,
        )
    }

    @Test
    fun `repeated successful invocation preserves the original result marker`() {
        val dependencies = FakeDependencies(temporaryDirectory)
        DesktopWindowsPackageSmoke.runWith(dependencies)

        assertThrows(FileAlreadyExistsException::class.java) {
            DesktopWindowsPackageSmoke.runWith(dependencies)
        }

        assertEquals("OZERO_WINDOWS_PACKAGE_SMOKE_OK", Files.readString(dependencies.outputPath))
        assertEquals(
            listOf("warp", "health", "rollback", "hev", "write", "warp", "health", "rollback", "hev", "write"),
            dependencies.completedSteps,
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failureCaseNames")
    fun `orchestration stops at each failing boundary and preserves completed diagnostics`(caseName: String) {
        val case = failureCases().single { it.name == caseName }
        val dependencies = FakeDependencies(temporaryDirectory).apply(case.configure)
        val stages = mutableListOf<String>()

        val failure = assertThrows(case.exceptionType) {
            DesktopWindowsPackageSmoke.runWith(dependencies, stages::add)
        }

        case.message?.let { assertEquals(it, failure.message) }
        assertEquals(case.expectedStages, stages)
        assertEquals(case.expectedSteps, dependencies.completedSteps)
        if (case.expectedOutputContents == null) {
            assertFalse(Files.exists(dependencies.outputPath))
        } else {
            assertEquals(case.expectedOutputContents, Files.readString(dependencies.outputPath))
        }
    }

    fun failureCaseNames(): Stream<String> = failureCases().stream().map { it.name }

    fun retryableFailureNames(): Stream<String> = retryableFailures().stream().map { it.name }

    private fun retryableFailures(): List<RetryableFailure> = listOf(
        RetryableFailure(
            "generated WARP process",
            FailurePoint.GENERATED_WARP,
            "generated WARP failure",
            listOf("warp"),
        ),
        RetryableFailure(
            "broker package health check",
            FailurePoint.HEALTH_CHECK,
            "broker health failure",
            listOf("warp", "health"),
        ),
        RetryableFailure(
            "WARP lease rollback",
            FailurePoint.ROLLBACK,
            "WARP rollback failure",
            listOf("warp", "health", "rollback"),
        ),
        RetryableFailure(
            "HEV package traffic",
            FailurePoint.HEV,
            "HEV traffic failure",
            listOf("warp", "health", "rollback", "hev"),
        ),
    )

    private data class RetryableFailure(
        val name: String,
        val point: FailurePoint,
        val message: String,
        val expectedSteps: List<String>,
    )

    private fun failureCases(): List<FailureCase> = startupFailureCases() + resultFailureCases()

    private fun startupFailureCases(): List<FailureCase> = hostFailureCases() + runtimeStartupFailureCases()

    private fun hostFailureCases(): List<FailureCase> = listOf(
        FailureCase(
            name = "non-Windows host",
            configure = { windows = false },
            expectedStages = emptyList(),
            expectedSteps = emptyList(),
            message = "Windows package smoke is available only on Windows",
        ),
        FailureCase(
            name = "elevated UI token",
            configure = { elevation = WindowsElevationStatus.ELEVATED },
            expectedStages = listOf("package:platform-verified"),
            expectedSteps = emptyList(),
            message = "Installed Windows package smoke must run with an unelevated UI token",
        ),
        FailureCase(
            name = "unknown UI token",
            configure = { elevation = WindowsElevationStatus.UNKNOWN },
            expectedStages = listOf("package:platform-verified"),
            expectedSteps = emptyList(),
            message = "Installed Windows package smoke must run with an unelevated UI token",
        ),
    )

    private fun runtimeStartupFailureCases(): List<FailureCase> = listOf(
        FailureCase(
            name = "generated WARP profile failure",
            configure = { failAt = FailurePoint.GENERATED_WARP },
            expectedStages = listOf(
                "package:platform-verified",
                "package:unelevated-token-verified",
                "package:generated-warp-started",
            ),
            expectedSteps = listOf("warp"),
            message = "generated WARP failure",
        ),
        FailureCase(
            name = "broker health failure",
            configure = { failAt = FailurePoint.HEALTH_CHECK },
            expectedStages = listOf(
                "package:platform-verified",
                "package:unelevated-token-verified",
                "package:generated-warp-started",
                "generated-warp-verified",
                "package:warp-runtime-verified",
                "package:health-check-started",
                "package:broker-health-check-started",
                "package:broker-health-connected",
                "package:broker-health-check-failed",
            ),
            expectedSteps = listOf("warp", "health"),
            message = "broker health failure",
        ),
        FailureCase(
            name = "WARP rollback failure",
            configure = { failAt = FailurePoint.ROLLBACK },
            expectedStages = listOf(
                "package:platform-verified",
                "package:unelevated-token-verified",
                "package:generated-warp-started",
                "generated-warp-verified",
                "package:warp-runtime-verified",
                "package:health-check-started",
                "package:broker-health-check-started",
                "package:broker-health-connected",
                "package:broker-health-verified",
                "package:health-verified",
                "package:warp-rollback-started",
            ),
            expectedSteps = listOf("warp", "health", "rollback"),
            message = "WARP rollback failure",
        ),
        FailureCase(
            name = "HEV traffic failure",
            configure = { failAt = FailurePoint.HEV },
            expectedStages = listOf(
                "package:platform-verified",
                "package:unelevated-token-verified",
                "package:generated-warp-started",
                "generated-warp-verified",
                "package:warp-runtime-verified",
                "package:health-check-started",
                "package:broker-health-check-started",
                "package:broker-health-connected",
                "package:broker-health-verified",
                "package:health-verified",
                "package:warp-rollback-started",
                "rollback-verified",
                "package:warp-rollback-verified",
                "package:hev-started",
            ),
            expectedSteps = listOf("warp", "health", "rollback", "hev"),
            message = "HEV traffic failure",
        ),
    )

    private fun resultFailureCases(): List<FailureCase> = listOf(
        FailureCase(
            name = "missing user temp directory",
            configure = { localAppData = null },
            expectedStages = stagesThroughHev,
            expectedSteps = listOf("warp", "health", "rollback", "hev"),
            message = "The Windows package smoke user directory is not configured",
        ),
        FailureCase(
            name = "missing result path",
            configure = { resultPathValue = null },
            expectedStages = stagesThroughHev,
            expectedSteps = listOf("warp", "health", "rollback", "hev"),
            message = "The Windows package smoke result path is not configured",
        ),
        FailureCase(
            name = "result outside user temp directory",
            configure = { resultPathValue = temporaryDirectory.resolve("outside.result").toString() },
            expectedStages = stagesThroughHev,
            expectedSteps = listOf("warp", "health", "rollback", "hev"),
            message = "The Windows package smoke result must stay in the user temp directory",
        ),
        FailureCase(
            name = "blank temp location",
            configure = { localAppData = " " },
            expectedStages = stagesThroughHev,
            expectedSteps = listOf("warp", "health", "rollback", "hev"),
            message = "The Windows package smoke user directory is not configured",
        ),
        FailureCase(
            name = "blank marker location",
            configure = { resultPathValue = " " },
            expectedStages = stagesThroughHev,
            expectedSteps = listOf("warp", "health", "rollback", "hev"),
            message = "The Windows package smoke result path is not configured",
        ),
        FailureCase(
            name = "marker path traverses out of user temp",
            configure = { resultPathValue = outputPath.parent.resolve("../outside.result").toString() },
            expectedStages = stagesThroughHev,
            expectedSteps = listOf("warp", "health", "rollback", "hev"),
            message = "The Windows package smoke result must stay in the user temp directory",
        ),
        FailureCase(
            name = "existing result marker is never overwritten",
            configure = { Files.writeString(outputPath, "existing") },
            expectedStages = stagesThroughHev,
            expectedSteps = listOf("warp", "health", "rollback", "hev", "write"),
            message = null,
            exceptionType = FileAlreadyExistsException::class.java,
            expectedOutputContents = "existing",
        ),
    )

    private data class FailureCase(
        val name: String,
        val configure: FakeDependencies.() -> Unit,
        val expectedStages: List<String>,
        val expectedSteps: List<String>,
        val message: String?,
        val exceptionType: Class<out Throwable> = IllegalStateException::class.java,
        val expectedOutputContents: String? = null,
    )

    private enum class FailurePoint {
        GENERATED_WARP,
        HEALTH_CHECK,
        ROLLBACK,
        HEV,
    }

    private class FakeDependencies(root: Path) : DesktopWindowsPackageSmoke.Dependencies {
        private val tempDirectory = Files.createDirectory(Files.createTempDirectory(root, "user-").resolve("Temp"))
        val outputPath = tempDirectory.resolve("windows-smoke.result")
        val completedSteps = mutableListOf<String>()
        var windows = true
        var elevation = WindowsElevationStatus.UNELEVATED
        var failAt: FailurePoint? = null
        var localAppData: String? = tempDirectory.parent.toString()
        var resultPathValue: String? = outputPath.toString()

        override fun isWindows(): Boolean = windows

        override fun elevationStatus(): WindowsElevationStatus = elevation

        override suspend fun verifyGeneratedWarp(reportStage: (String) -> Unit) {
            completedSteps += "warp"
            failIf(FailurePoint.GENERATED_WARP, "generated WARP failure")
            reportStage("generated-warp-verified")
        }

        override fun healthCheck(requestId: UUID, reportStage: (String) -> Unit) {
            assertTrue(requestId.toString().isNotBlank())
            completedSteps += "health"
            reportStage("connected")
            failIf(FailurePoint.HEALTH_CHECK, "broker health failure")
        }

        override fun verifyWarpFailureRollback(reportStage: (String) -> Unit) {
            completedSteps += "rollback"
            failIf(FailurePoint.ROLLBACK, "WARP rollback failure")
            reportStage("rollback-verified")
        }

        override fun verifyHevTraffic(reportStage: (String) -> Unit) {
            completedSteps += "hev"
            failIf(FailurePoint.HEV, "HEV traffic failure")
            reportStage("hev-verified")
        }

        override fun environment(name: String): String? = when (name) {
            "LOCALAPPDATA" -> localAppData
            "OZERO_WINDOWS_PACKAGE_SMOKE_RESULT" -> resultPathValue
            else -> error("Unexpected environment lookup: $name")
        }

        override fun writeSuccess(resultPath: Path) {
            completedSteps += "write"
            super.writeSuccess(resultPath)
        }

        private fun failIf(point: FailurePoint, message: String) {
            if (failAt == point) error(message)
        }
    }

    companion object {
        private val stagesThroughHev = listOf(
            "package:platform-verified",
            "package:unelevated-token-verified",
            "package:generated-warp-started",
            "generated-warp-verified",
            "package:warp-runtime-verified",
            "package:health-check-started",
            "package:broker-health-check-started",
            "package:broker-health-connected",
            "package:broker-health-verified",
            "package:health-verified",
            "package:warp-rollback-started",
            "rollback-verified",
            "package:warp-rollback-verified",
            "package:hev-started",
            "hev-verified",
        )
    }
}
