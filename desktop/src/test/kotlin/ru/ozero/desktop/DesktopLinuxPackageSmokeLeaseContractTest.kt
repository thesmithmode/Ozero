package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

class DesktopLinuxPackageSmokeLeaseContractTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `either malformed lease prevents cancellation and clears both token buffers`() {
        val invalid = listOf(
            Metadata(null, 32),
            Metadata(-1, 32),
            Metadata(65_536, 32),
            Metadata(443, null),
            Metadata(443, 31),
            Metadata(443, 33),
        )
        for (index in 0..1) {
            for (bad in invalid) {
                val driver = Driver(validMetadata().apply { set(index, bad) })
                assertThrows(IllegalStateException::class.java) { run(driver) }
                assertEquals(2, driver.issued.size)
                assertTrue(driver.stopped.isEmpty())
                assertEquals(0, driver.cancellations)
                assertCleaned(driver)
            }
        }
    }

    @Test
    fun `failure stopping either valid lease still erases both credentials before closing`() {
        for (index in 0..1) {
            val driver = Driver(validMetadata(), failStopAt = index)
            val failure = assertThrows(IOException::class.java) { run(driver) }
            assertSame(driver.stopFailure, failure)
            assertEquals(driver.issued.take(index + 1), driver.stopped)
            assertEquals(0, driver.cancellations)
            assertCleaned(driver)
        }
    }

    @ParameterizedTest
    @EnumSource(MissingDiagnostic::class)
    @Timeout(10)
    fun `incomplete persisted request or route diagnostic times out before authorization checks`(
        missing: MissingDiagnostic,
    ) {
        val store = DesktopLogStore(directory.resolve("desktop.log"))
        val driver = Driver(validMetadata())
        for (entry in MissingDiagnostic.entries) {
            if (entry != missing) store.append(DesktopLogStore.Level.ERROR, "broker", entry.entry)
        }

        val failure = assertThrows(IllegalStateException::class.java) { run(driver, store) }

        assertTrue(failure.message.orEmpty().contains(missing.expected), failure.message)
        assertEquals(driver.issued, driver.stopped)
        assertEquals(1, driver.cancellations)
        assertEquals(missing.routes, driver.routeValidationRequested)
        assertFalse(driver.authorizationChecked)
        assertCleaned(driver)
    }

    enum class MissingDiagnostic(val entry: String, val expected: String, val routes: Boolean) {
        REJECTION(
            "Remote helper request requestId=12345678-1234-1234-1234-123456789abc " +
                "failed: HelperError: Request mode is unsupported",
            "rejection details",
            false,
        ),
        REQUEST_STACK("validate_session_start_payload", "diagnostic stack", false),
        ROUTE_FAILURE("Route plan schema is invalid", "production validation", true),
        ROUTE_STACK("validate_routes_request", "route validation stack", true),
    }

    private fun validMetadata() = mutableListOf(Metadata(null, null), Metadata(null, null))

    private fun run(driver: Driver, store: DesktopLogStore = DesktopLogStore(directory.resolve("desktop.log"))) {
        DesktopLinuxPackageSmoke.runInstalledHelperSessionSmoke(
            store,
            driver,
            1000,
            directory.resolve("helper"),
            warpReadinessSmoke = { error("Unexpected WARP probe") },
        )
    }

    private fun assertCleaned(driver: Driver) {
        assertEquals(1, driver.closeCount)
        assertTrue(driver.clearedAtClose)
        assertTrue(driver.tokens.all { bytes -> bytes.all { it == 0.toByte() } })
    }

    private data class Metadata(val port: Int?, val length: Int?)

    private class Driver(
        private val metadata: List<Metadata>,
        private val failStopAt: Int? = null,
    ) : DesktopLinuxPackageSmoke.InstalledHelperSmokeDriver {
        val issued = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val tokens = mutableListOf<ByteArray>()
        val stopFailure = IOException("lease cleanup failed")
        var cancellations = 0
        var routeValidationRequested = false
        var authorizationChecked = false
        var closeCount = 0
        var clearedAtClose = false

        override fun start(leaseId: String, payload: JSONObject, timeoutMillis: Long): LinuxHelperSessionLease {
            assertEquals("byedpi", payload.getString("mode"))
            assertTrue(payload.getInt("listenPort") in 1024..65_535)
            assertEquals(15_000L, timeoutMillis)
            val index = issued.size
            val (port, length) = metadata[index]
            val token = length?.let { size -> ByteArray(size) { 7 }.also(tokens::add) }
            issued += leaseId
            val pid = index + 100L
            val ready = LinuxHelperReady(ready = "READY $pid", pid = pid, port = port, token = token)
            return LinuxHelperSessionLease(leaseId, ready, CompletableFuture()) {
                stopped += leaseId
                if (index == failStopAt) throw stopFailure
            }
        }

        override fun stop(leaseId: String) = Unit
        override fun verifyUnknownStopDidNotLaunch() = Unit
        override fun verifySingleProductionLaunch(helperPath: Path) = Unit
        override fun startInvalidRequest(leaseId: String) = IllegalArgumentException("rejected")
        override fun verifyPkexecCancellation(helperPath: Path, uid: Long) = error("Unexpected cancellation")

        override fun cancelPendingSmokeStart(uid: Long): Boolean {
            cancellations++
            return true
        }

        override fun startInvalidRoutesRequest() {
            routeValidationRequested = true
        }

        override fun verifyAuthorizationCleanup(uid: Long) {
            authorizationChecked = true
        }

        override fun close() {
            clearedAtClose = tokens.all { bytes -> bytes.all { it == 0.toByte() } }
            closeCount++
        }
    }
}
