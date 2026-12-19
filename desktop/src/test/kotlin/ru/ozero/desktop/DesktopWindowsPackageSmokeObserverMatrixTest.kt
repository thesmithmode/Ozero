package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import kotlin.concurrent.thread

class DesktopWindowsPackageSmokeObserverMatrixTest {
    @TempDir
    private lateinit var tempDirectory: Path

    @Test
    fun `empty route and observer inputs cannot publish a request in the working directory`() {
        assertThrows(IllegalArgumentException::class.java) { DesktopWindowsPackageSmoke.routeSnapshot(emptySet()) }
        for (configured in listOf(null, "", "   ")) {
            val error = assertThrows(IllegalStateException::class.java) {
                DesktopWindowsPackageSmoke.observerDirectory(configured)
            }
            assertEquals("The Windows route observer is not configured", error.message)
        }
        val nested = tempDirectory.resolve("observer").resolve("..")
        val configured = DesktopWindowsPackageSmoke.observerDirectory(nested.toString())
        assertEquals(tempDirectory.toAbsolutePath().normalize(), configured)
    }

    @Test
    fun `observer stops waiting at the deadline without accepting a missing response`() {
        val ticks = ArrayDeque(listOf(0L, TimeUnit.SECONDS.toNanos(20)))
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.awaitObserverResponse(tempDirectory.resolve("missing"), ticks::removeFirst)
        }
        assertEquals("The Windows route observer timed out", failure.message)
        assertTrue(ticks.isEmpty())
    }

    @Test
    fun `route and service snapshots validate responses sort rows and report stages`() {
        val directory = observerDirectory()
        val stages = mutableListOf<String>()
        val routeValues = listOf("192.0.2.77/32", "198.51.100.1/32")
        val routeRows = listOf(
            "198.51.100.1/32|12|192.0.2.1|5|up|static",
            "192.0.2.77/32|7|0.0.0.0|0|up|tunnel",
        )

        val routes = withResponse(directory, routeRows) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                directory,
                "ROUTES",
                routeValues,
                stages::add,
            )
        }

        assertEquals(routeRows.sorted(), routes)
        assertEquals(
            listOf(
                "package:warp-rollback-route-query-requested",
                "package:warp-rollback-route-query-result-validated",
            ),
            stages,
        )

        val serviceNames = listOf(
            "AmneziaWGTunnel\$ozeroABC123456",
            "WireGuardTunnel\$ozeroABC123456",
        )
        val services = withResponse(directory, listOf(serviceNames.first())) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                directory,
                "SERVICES",
                serviceNames,
            )
        }
        assertEquals(listOf(serviceNames.first()), services)
    }

    @Test
    fun `observer rejects malformed directory operation values nonce and route rows`() {
        val missingChildren = Files.createTempDirectory(tempDirectory, "observer-missing-")
        assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                missingChildren,
                "ROUTES",
                listOf("192.0.2.1/32"),
            )
        }

        val directory = observerDirectory()
        assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                directory,
                "INVALID",
                listOf("192.0.2.1/32"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(directory, "ROUTES", emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                directory,
                "ROUTES",
                listOf("not-a-route"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                directory,
                "ROUTES",
                (0..64).map { "192.0.2.$it/32" },
            )
        }

        val badNonce = assertThrows(IllegalStateException::class.java) {
            withResponse(directory, listOf("192.0.2.1/32|1|0.0.0.0|0|up|static"), nonce = "wrong") {
                DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                    directory,
                    "ROUTES",
                    listOf("192.0.2.1/32"),
                )
            }
        }
        assertEquals("The Windows route observer rejected its snapshot request", badNonce.message)

        assertThrows(IllegalStateException::class.java) {
            withResponse(directory, listOf("192.0.2.2/32|1|0.0.0.0|0|up|static")) {
                DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                    directory,
                    "ROUTES",
                    listOf("192.0.2.1/32"),
                )
            }
        }
        assertThrows(IllegalStateException::class.java) {
            withResponse(directory, listOf("not-a-service")) {
                DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                    directory,
                    "SERVICES",
                    listOf("AmneziaWGTunnel\$ozeroABC123456"),
                )
            }
        }
    }

    @Test
    fun `observer validates directory shape response file and service allowlist`() {
        val plainDirectory = Files.createDirectory(tempDirectory.resolve("observer-plain"))
        assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                plainDirectory,
                "ROUTES",
                listOf("192.0.2.1/32"),
            )
        }

        val directory = observerDirectory()
        assertThrows(IllegalStateException::class.java) {
            withResponse(directory, emptyList(), header = "REJECTED") {
                DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                    directory,
                    "SERVICES",
                    listOf("WireGuardTunnel\$ozeroABC123456"),
                )
            }
        }

        val badResponseDirectory = observerDirectory()
        val responseThread = thread(name = "windows-package-smoke-non-file-response-test", isDaemon = true) {
            val request = awaitRequest(badResponseDirectory)
            val nonce = Files.readAllLines(request).first()
            Files.createDirectory(badResponseDirectory.resolve("responses/$nonce.response"))
        }
        try {
            assertThrows(IllegalStateException::class.java) {
                DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                    badResponseDirectory,
                    "ROUTES",
                    listOf("192.0.2.1/32"),
                )
            }
        } finally {
            responseThread.join(TimeUnit.SECONDS.toMillis(2))
            assertTrue(!responseThread.isAlive, "The observer did not create its response directory")
        }
    }

    @Test
    fun `observer rejects mixed operations and invalid numeric prefixes before publishing any request`() {
        val directory = observerDirectory()
        val route = "192.0.2.1/32"
        val service = "WireGuardTunnel\$ozeroABC123456"
        val invalid = listOf(
            "ROUTES" to listOf(route, service),
            "SERVICES" to listOf(service, route),
            "SERVICES" to listOf("WireGuardTunnel\$ozeroABC1234567"),
            "ROUTES" to listOf("198.51.100.300/32"),
            "ROUTES" to listOf("192.0.2.1/33"),
            "ROUTES" to listOf("2001:db8::1/129"),
            "ROUTES" to listOf("2001::db8::1/64"),
            "ROUTES" to listOf("192.0.2.1/+2"),
        )
        for ((operation, values) in invalid) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                DesktopWindowsPackageSmoke.requestObserverSnapshotAt(directory, operation, values)
            }
            assertEquals("The Windows route observer input is invalid", failure.message)
        }
        assertEquals(0L, Files.list(directory.resolve("requests")).use { it.count() })
    }

    @Test
    fun `observer cannot publish to an incomplete exchange directory`() {
        val directory = tempDirectory.resolve("not-configured")
        repeat(2) { attempt ->
            if (attempt == 1) Files.createDirectories(directory.resolve("requests"))
            val failure = assertThrows(IllegalStateException::class.java) {
                DesktopWindowsPackageSmoke.requestObserverSnapshotAt(directory, "ROUTES", listOf("192.0.2.1/32"))
            }
            assertEquals("The Windows route observer is unavailable", failure.message)
        }
        assertEquals(0L, Files.list(directory.resolve("requests")).use { it.count() })
    }

    @Test
    fun `observer accepts IPv6 prefixes and the maximum request value count`() {
        val directory = observerDirectory()
        val prefixes = (0 until 64).map { "2001:db8::$it/128" }

        val rows = withResponse(directory, emptyList()) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(directory, "ROUTES", prefixes)
        }

        assertEquals(emptyList<String>(), rows)
    }

    @Test
    fun `rollback lease assertion distinguishes pending cleanup ownership`() {
        assertTrue(
            runCatching {
                DesktopWindowsPackageSmoke.requireInstalledWarpRollbackLease(
                    DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                    failureInjectedAfterLease = true,
                    diagnosticFailure = null,
                )
            }.isSuccess,
        )

        val diagnostic = IllegalStateException("diagnostic")
        val wrongResult = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.requireInstalledWarpRollbackLease(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                failureInjectedAfterLease = true,
                diagnosticFailure = diagnostic,
            )
        }
        assertSame(diagnostic, wrongResult.cause)

        val missingInjection = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.requireInstalledWarpRollbackLease(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                failureInjectedAfterLease = false,
                diagnosticFailure = diagnostic,
            )
        }
        assertSame(diagnostic, missingInjection.cause)
    }

    private fun observerDirectory(): Path = Files.createTempDirectory(tempDirectory, "observer-").also { directory ->
        Files.createDirectory(directory.resolve("requests"))
        Files.createDirectory(directory.resolve("responses"))
    }

    private fun <T> withResponse(
        directory: Path,
        rows: List<String>,
        nonce: String? = null,
        header: String? = null,
        block: () -> T,
    ): T {
        val responseThread = thread(name = "windows-package-smoke-observer-test", isDaemon = true) {
            val request = awaitRequest(directory)
            val actualNonce = Files.readAllLines(request).first()
            val responseNonce = nonce ?: actualNonce
            Files.writeString(
                directory.resolve("responses/$actualNonce.response"),
                (listOf(header ?: "OK|$responseNonce") + rows).joinToString("\n", postfix = "\n"),
            )
        }
        return try {
            block()
        } finally {
            responseThread.join(TimeUnit.SECONDS.toMillis(2))
            assertTrue(!responseThread.isAlive, "The test observer did not answer the request")
        }
    }

    private fun awaitRequest(directory: Path): Path {
        val requestDirectory = directory.resolve("requests")
        val responseDirectory = directory.resolve("responses")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            Files.list(requestDirectory).use { files ->
                files.filter { it.fileName.toString().endsWith(".request") }
                    .filter { request ->
                        val nonce = request.fileName.toString().removeSuffix(".request")
                        !Files.exists(responseDirectory.resolve("$nonce.response"))
                    }
                    .findFirst()
                    .orElse(null)
                    ?.let { return it }
            }
            Thread.sleep(2)
        }
        error("The observer request was not created")
    }
}
