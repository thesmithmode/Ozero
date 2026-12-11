package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopWindowsPackageSmokeObserverRouteRowsMatrixTest {
    @TempDir
    private lateinit var tempDirectory: Path

    @Test
    fun `route observer rejects every malformed route tuple field`() {
        val prefix = "192.0.2.1/32"
        val malformedRows = listOf(
            "$prefix|1|0.0.0.0|0|up", // wrong field count
            "$prefix|x|0.0.0.0|0|up|static", // non-numeric interface index
            "$prefix|0|0.0.0.0|0|up|static", // zero interface index
            "$prefix|1||0|up|static", // missing next hop
            "$prefix|1|0.0.0.0|x|up|static", // non-numeric route metric
            "$prefix|1|0.0.0.0|-1|up|static", // negative route metric
            "$prefix|1|0.0.0.0|0|bad field|static", // unsafe state field
            "$prefix|1|0.0.0.0|0|up|bad/field", // unsafe protocol field
        )

        malformedRows.forEach { row ->
            val directory = observerDirectory()
            withObserverRows(directory, listOf(row)) {
                assertThrows(IllegalStateException::class.java) {
                    DesktopWindowsPackageSmoke.requestObserverSnapshotAt(directory, "ROUTES", listOf(prefix))
                }
            }
        }
    }

    @Test
    fun `route observer accepts empty snapshots and ignores broken stage reporters`() {
        val directory = observerDirectory()
        val snapshot = withObserverRows(directory, listOf("", "  ")) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                directory,
                "ROUTES",
                listOf("192.0.2.1/32"),
                reportStage = { error("diagnostic observer must not break smoke") },
            )
        }

        assertEquals(emptyList<String>(), snapshot)

        val servicesDirectory = observerDirectory()
        val services = withObserverRows(servicesDirectory, emptyList()) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                servicesDirectory,
                "SERVICES",
                listOf("AmneziaWGTunnel\$ozeroABC123456"),
            )
        }
        assertEquals(emptyList<String>(), services)
    }

    @Test
    fun `registry snapshot distinguishes absent and installed tunnel services`() {
        val tunnelName = "ozeroABC123456"
        val expectedService = "AmneziaWGTunnel\$${tunnelName}"

        val absentDirectory = observerDirectory()
        val absent = withObserverRows(absentDirectory, emptyList()) {
            DesktopWindowsPackageSmoke.warpTunnelServiceExists(tunnelName, absentDirectory)
        }

        val installedDirectory = observerDirectory()
        val installed = withObserverRows(installedDirectory, listOf(expectedService)) {
            DesktopWindowsPackageSmoke.warpTunnelServiceExists(tunnelName, installedDirectory)
        }

        assertEquals(false, absent)
        assertEquals(true, installed)
    }

    @Test
    fun `package smoke preflight rejects empty route snapshots and malformed tunnel identities`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWindowsPackageSmoke.routeSnapshot(emptySet())
        }

        listOf(
            "",
            "ozero123",
            "ozero1234567890",
            "ozeroABC123456-",
            "another-prefix123456789",
            "ozeroABC123456/../escape",
        ).forEach { invalidName ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopWindowsPackageSmoke.warpTunnelServiceExists(invalidName)
            }
        }
    }

    @Test
    fun `observer rejects unavailable directory before waiting for a response`() {
        val unavailableDirectory = Files.createDirectory(tempDirectory.resolve("observer-unavailable"))

        assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.requestObserverSnapshotAt(
                unavailableDirectory,
                "ROUTES",
                listOf("192.0.2.7/32"),
            )
        }
    }

    private fun observerDirectory(): Path = Files.createTempDirectory(tempDirectory, "route-rows-").also {
        Files.createDirectory(it.resolve("requests"))
        Files.createDirectory(it.resolve("responses"))
    }

    private fun <T> withObserverRows(directory: Path, rows: List<String>, action: () -> T): T {
        val observer = thread(name = "windows-route-row-observer", isDaemon = true) {
            val requestDirectory = directory.resolve("requests")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var request: Path? = null
            while (request == null && System.nanoTime() < deadline) {
                Files.list(requestDirectory).use { files ->
                    request = files.filter { it.fileName.toString().endsWith(".request") }
                        .findFirst()
                        .orElse(null)
                }
                if (request == null) Thread.sleep(1)
            }
            val actual = requireNotNull(request) { "Smoke did not request an observer snapshot" }
            val nonce = Files.readAllLines(actual).first()
            Files.writeString(
                directory.resolve("responses/$nonce.response"),
                (listOf("OK|$nonce") + rows).joinToString("\n", postfix = "\n"),
                Charsets.US_ASCII,
            )
        }
        try {
            return action()
        } finally {
            observer.join(TimeUnit.SECONDS.toMillis(2))
            assertTrue(!observer.isAlive, "The test observer did not answer the request")
        }
    }
}
