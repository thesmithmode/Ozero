package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class UrnetworkHostFailureBoundaryTest {
    private var closes = 0

    @Test
    fun `packaged Wintun either stages a nonempty DLL or fails before invoking the platform opener`() {
        val resource = "/native/warp/windows-x86_64/wintun.dll"
        val bundled = javaClass.getResource(resource) != null
        var opened = false
        val error = assertThrows(IOException::class.java) {
            UrnetworkDesktopHostAdapter.openWindowsTunnel { path, options ->
                opened = true
                assertEquals(tunnel.name, options.name)
                assertTrue(java.nio.file.Files.size(path) > 0)
                throw IOException("fake opener")
            }
        }
        assertEquals(bundled, opened)
        val expected = if (bundled) "fake opener" else "A required Wintun runtime is missing from the desktop package"
        assertEquals(expected, error.message)
    }

    @Test
    fun `failed start after cancellation retains pending startup cleanup for an explicit retry`() {
        lateinit var connection: UrnetworkDesktopConnection
        val pending = UrnetworkStartupCleanupException(IOException("unavailable")) { closes++ }
        connection = UrnetworkDesktopConnection(host()) {
            val preparing = assertThrows(IllegalStateException::class.java) { connection.prepareEgressTarget(true) }
            assertEquals("URnetwork is already starting or connected", preparing.message)
            assertTrue(connection.cancelConnect())
            assertFalse(Thread.currentThread().isInterrupted)
            val retry = assertThrows(IllegalStateException::class.java) { connection.connect(true) }
            assertEquals("URnetwork startup cleanup is still pending", retry.message)
            val egressRetry = assertThrows(IllegalStateException::class.java) { connection.prepareEgressTarget(true) }
            assertEquals("URnetwork startup cleanup is still pending", egressRetry.message)
            throw pending
        }
        try {
            assertSame(pending, assertThrows(UrnetworkStartupCleanupException::class.java) { connection.connect(true) })
            assertFalse(connection.startupCleanupComplete())
            assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
            assertSame(pending, connection.snapshot().diagnosticFailure)
            connection.disconnect()
            assertTrue(connection.startupCleanupComplete())
            assertNull(connection.snapshot().diagnosticFailure)
            assertEquals(1, closes)
        } finally {
            Thread.interrupted()
        }
    }

    private val tunnel = object : PacketTunnelDevice {
        override val name = "OzeroUrnet"
        override fun readPacket(): ByteArray? = null
        override fun writePacket(packet: ByteArray) = Unit
        override fun close() {
            closes++
        }
    }

    private fun host() = UrnetworkDesktopHostAdapter(
        Path.of("."),
        "fixture",
        tunnelFactory = UrnetworkTunnelFactory { ManagedUrnetworkTunnel(tunnel) },
        endpointResolver = { listOf("192.0.2.1") },
    )

    @Test
    fun `unknown host rejects the default tunnel and never creates native storage`() {
        val capabilities = UrnetworkDesktopCapability.HOST_RUNTIME
        val os = System.clearProperty("os.name")
        val arch = System.clearProperty("os.arch")
        try {
            assertFalse(UrnetworkDesktopHostAdapter.isSupportedPlatform())
            assertFalse(capabilities.runtimeAvailable)
            assertThrows(IllegalArgumentException::class.java) { UrnetworkNativeLibrary.load(".") }
            val diagnostic = UrnetworkDesktopAvailability.diagnose(null)
            assertEquals("unknown unknown", diagnostic.target)
            assertEquals(UrnetworkDesktopAvailability.Code.UNSUPPORTED_PLATFORM, diagnostic.code)
            val host = UrnetworkDesktopHostAdapter(Path.of("."), "fixture")
            assertThrows(UnsupportedOperationException::class.java) { host.start(true) }
            assertThrows(UnsupportedOperationException::class.java) { host.prepareEgressTarget(true) }
        } finally {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", arch)
        }
    }

    @Test
    fun `Windows prepared connection remains owned until disconnect even after rejected duplicate preparation`() {
        val os = System.setProperty("os.name", "Windows 11")
        try {
            val connection = UrnetworkDesktopConnection(host())
            val target = connection.prepareEgressTarget(true)
            assertNull(target.metadata.parentHelperLeaseId)
            assertEquals(UrnetworkDesktopConnection.State.STARTING, connection.snapshot().state)
            assertThrows(IllegalStateException::class.java) { connection.prepareEgressTarget(true) }
            assertThrows(IllegalStateException::class.java) { connection.connect(true) }
            assertThrows(IllegalArgumentException::class.java) { target.start(emptyList()) }
            assertFalse(target.isReady)
            assertFalse(connection.markVerified())
            assertTrue(connection.snapshot().cleanupPending)
            target.close()
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            connection.disconnect()
            assertEquals(1, closes)
            assertFalse(connection.snapshot().cleanupPending)
        } finally {
            System.setProperty("os.name", os)
        }
    }

    @Test
    fun `live egress readiness follows the SDK and late exits never reopen a closed target`() {
        for (exceptional in listOf(false, true)) {
            var ready = true
            val exit = CompletableFuture<Throwable>()
            val metadata = UrnetworkDesktopHostAdapter.createEgressMetadata(
                tunnel.name,
                UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints { listOf("192.0.2.1") },
            )
            val target = UrnetworkDesktopEgressTarget(metadata, tunnel, null) { _, _ ->
                object : UrnetworkDesktopRuntimeSession {
                    override fun isReady() = ready
                    override fun exitSignal() = exit
                    override fun close() = tunnel.close()
                }
            }
            target.start(metadata.bypassRoutes)
            assertTrue(target.isReady)
            assertThrows(IllegalStateException::class.java) { target.start(metadata.bypassRoutes) }
            ready = false
            assertFalse(target.isReady)
            target.close()
            val error = IOException()
            if (exceptional) exit.completeExceptionally(error) else exit.complete(error)
            assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
            assertFalse(target.isReady)
        }
        assertEquals(2, closes)
    }

    @Test
    fun `interrupted connect preserves a session with failed cleanup until disconnect succeeds`() {
        lateinit var connection: UrnetworkDesktopConnection
        val failure = IOException()
        connection = UrnetworkDesktopConnection(host()) {
            assertTrue(connection.cancelConnect())
            assertFalse(Thread.currentThread().isInterrupted)
            object : UrnetworkDesktopRuntimeSession {
                override fun isReady() = false
                override fun exitSignal() = CompletableFuture<Throwable>()
                override fun close() {
                    if (++closes <= 2) throw failure
                }
            }
        }
        try {
            assertSame(failure, assertThrows(IOException::class.java) { connection.connect(true) })
            assertTrue(connection.snapshot().cleanupPending)
            assertSame(failure, connection.snapshot().diagnosticFailure)
            assertThrows(IllegalStateException::class.java) { connection.prepareEgressTarget(true) }
            assertSame(failure, assertThrows(IOException::class.java) { connection.disconnect() })
            assertEquals("URnetwork cleanup failed", connection.snapshot().failure)
            connection.disconnect()
            assertFalse(connection.snapshot().cleanupPending)
            assertNull(connection.snapshot().diagnosticFailure)
            assertEquals(3, closes)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `unsupported CPU and missing credentials produce distinct redacted diagnostics`() {
        for (os in listOf("Linux", "Windows")) {
            val invalid = JSONObject().put("clientJwt", JSONObject.NULL).put("instanceId", "private-value")
            val unsupported = UrnetworkDesktopAvailability.diagnose(invalid.toString(), os, "arm64")
            assertEquals(UrnetworkDesktopAvailability.Code.UNSUPPORTED_PLATFORM, unsupported.code)
            val missing = UrnetworkDesktopAvailability.diagnose(invalid.toString(), os, "amd64")
            assertEquals(UrnetworkDesktopAvailability.Code.MISSING_AUTH_FIELDS, missing.code)
            assertEquals(listOf("clientJwt"), missing.missingAuthenticationFields)
            assertFalse(missing.message.contains("private-value"))
            invalid.put("clientJwt", "private-value")
            val runtime = UrnetworkDesktopAvailability.diagnose(invalid.toString(), os, "amd64")
            assertEquals(UrnetworkDesktopAvailability.Code.MISSING_RUNTIME_FIELDS, runtime.code)
            invalid.put("extra", "private-value")
            val unknown = UrnetworkDesktopAvailability.diagnose(invalid.toString(), os, "amd64")
            assertEquals(UrnetworkDesktopAvailability.Code.INVALID_CONFIG, unknown.code)
            assertFalse(unknown.message.contains("private-value"))
        }
        assertEquals("??", UrnetworkDesktopLocation(null, "", "").summary())
        assertEquals("US/City", UrnetworkDesktopLocation("US", "", "City").summary())
        assertEquals("US/Region", UrnetworkDesktopLocation("US", "Region", "").summary())
    }
}
