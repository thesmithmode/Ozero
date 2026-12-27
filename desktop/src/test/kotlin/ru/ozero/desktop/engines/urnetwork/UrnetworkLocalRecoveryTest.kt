package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

@Isolated
class UrnetworkLocalRecoveryTest {
    @TempDir
    lateinit var storage: Path

    private val auth = UrnetworkDesktopAuthBootstrapperTest.FakeNative(
        loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""",
    )
    private val outbound = LinkedBlockingQueue<ByteArray>()
    private val sent = LinkedBlockingQueue<ByteArray>()
    private val received = mutableListOf<ByteArray>()
    private val events = mutableListOf<String>()
    private var reject = ""
    private var busy = 0L
    private var routeBusy = false
    private var tunnelBusy = false
    private lateinit var callback: UrnetworkNativeApi.PacketBatchCallback

    @Volatile
    private var connected: () -> Byte = { 1 }

    @Volatile
    private var providerReady: () -> Byte = { 1 }

    private val tunnel = object : PacketTunnelDevice {
        override val name = "OzeroUrnet"
        override fun readPacket(): ByteArray? = outbound.poll()
        override fun writePacket(packet: ByteArray) {
            received += packet
        }

        override fun close() {
            events += "tunnel"
            check(!tunnelBusy) { "busy tunnel" }
        }
    }

    private val deviceError = Memory(32).apply { setString(0, "offline") }
    private val api = object : UrnetworkNativeApi by auth.api {
        override fun urnet_new_device_local_with_defaults(
            space: Long,
            clientJwt: String,
            deviceDescription: String,
            deviceSpec: String,
            appVersion: String,
            instanceId: String,
            enableRpc: Byte,
            error: PointerByReference,
        ): Long {
            assertEquals(2L, space)
            assertEquals("client-jwt", clientJwt)
            assertEquals("instance-1", instanceId)
            if (reject == "silent-device") return 0
            if (reject == "device") {
                error.value = deviceError
                return 0
            }
            return 4
        }

        override fun urnet_device_local_open_connect_view_controller(device: Long) =
            if (reject == "controller") 0L else 5L

        override fun urnet_device_local_add_receive_packet_batch(
            device: Long,
            callback: UrnetworkNativeApi.PacketBatchCallback,
            userData: Pointer?,
        ): Long {
            this@UrnetworkLocalRecoveryTest.callback = callback
            return if (reject == "subscription") 0 else 6
        }

        override fun urnet_device_local_send_packet_batch(device: Long, bytes: Pointer, length: Int): Long {
            sent.add(bytes.getByteArray(0, length))
            return 1
        }

        override fun urnet_connect_view_controller_connect_best_available(controller: Long) {
            when (reject) {
                "connect" -> throw InterruptedException("cancelled")
                "pump" -> deliver(byteArrayOf(0))
            }
        }

        override fun urnet_connect_view_controller_get_connected(controller: Long) = connected()

        override fun urnet_ozero_provider_ready(controller: Long, expectedDestinationJson: String) = providerReady()

        override fun urnet_release(handle: Long): Byte {
            auth.released += handle
            return if (handle == busy) 0 else 1
        }
    }

    private fun deliver(batch: ByteArray) {
        Memory(batch.size.toLong()).use {
            it.write(0, batch, 0, batch.size)
            callback.invoke(null, it, batch.size)
        }
    }

    private val route = AutoCloseable {
        events += "route"
        check(!routeBusy) { "route busy" }
    }

    private val sdkLoader: (String) -> UrnetworkNativeLibrary.Loaded = { UrnetworkNativeLibrary.Loaded(api, "test") }

    private fun start() = UrnetworkDesktopSdkSession.start(tunnel, route, storage, "1.0", true, sdkLoader = sdkLoader)

    @Test
    fun `terms denial precedes all SDK access`() {
        var loaderCalled = false
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopSdkSession.start(tunnel, route, storage, "1.0", false, sdkLoader = {
                loaderCalled = true
                sdkLoader(it)
            })
        }
        assertFalse(loaderCalled)
        assertTrue(auth.released.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `device and controller startup errors retain suppressed tunnel cleanup failures`() {
        tunnelBusy = true
        for (stage in listOf("silent-device", "connect")) {
            reject = stage
            events.clear()
            val failure = assertThrows(UrnetworkStartupCleanupException::class.java) { start() }
            val cause = checkNotNull(failure.cause)
            if (stage == "silent-device") {
                assertEquals("URnetwork device could not be created", cause.message)
            } else {
                assertTrue(cause is InterruptedException)
            }
            assertEquals("busy tunnel", cause.suppressed.single().message)
            assertEquals(listOf("tunnel"), events)
            tunnelBusy = false
            failure.pendingCleanup.close()
            failure.pendingCleanup.close()
            assertEquals(listOf("tunnel", "tunnel", "route"), events)
            tunnelBusy = true
        }
    }

    @Test
    fun `connection exposes prepared connected failed and stopped egress states`() = withHost { host ->
        val connection = UrnetworkDesktopConnection(host)
        val target = connection.prepareEgressTarget(true)
        try {
            assertEquals(UrnetworkDesktopConnection.State.STARTING, connection.snapshot().state)
            target.start(target.metadata.bypassRoutes)
            assertEquals(UrnetworkDesktopConnection.State.CONNECTED, connection.snapshot().state)
            assertTrue(connection.markVerified())
            assertEquals(UrnetworkDesktopConnection.State.VERIFIED, connection.snapshot().state)
            connected = { 0 }
            assertTrue(target.exitSignal().get(3, TimeUnit.SECONDS) is IOException)
            assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
        } finally {
            connection.disconnect()
        }
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().cleanupPending)
        assertEquals(listOf("tunnel"), events)
    }

    @Test
    fun `native batches cross the bridge in both directions and malformed data ends the session`() {
        start().use { session ->
            val packet = byteArrayOf(0x45, 0, 0, 20)
            val batch = UrnetworkPacketBatchCodec.encode(listOf(packet))
            outbound.add(packet)
            assertArrayEquals(batch, sent.poll(3, TimeUnit.SECONDS))
            callback.invoke(null, null, 2)
            Memory(1).use {
                callback.invoke(null, it, 0)
                callback.invoke(null, it, 4 * 1024 * 1024 + 1)
            }
            deliver(batch)
            assertArrayEquals(packet, received.single())
            assertTrue(session.isReady())
            deliver(byteArrayOf(0))
            assertTrue(session.exitSignal().get(3, TimeUnit.SECONDS) is IOException)
            assertFalse(session.isReady())
        }
        assertEquals(listOf(3L, 6L, 5L, 4L, 2L, 1L), auth.released)
        assertEquals(listOf("tunnel", "route"), events)
    }

    @Test
    fun `startup rolls back only acquired handles on each failure including cancellation`() {
        for ((stage, expected) in mapOf(
            "device" to listOf(3L, 2L, 1L),
            "controller" to listOf(3L, 4L, 2L, 1L),
            "subscription" to listOf(3L, 5L, 4L, 2L, 1L),
            "pump" to listOf(3L, 6L, 5L, 4L, 2L, 1L),
            "connect" to listOf(3L, 6L, 5L, 4L, 2L, 1L),
        )) {
            reject = stage
            auth.released.clear()
            events.clear()
            val failure = assertThrows(Exception::class.java) { start().close() }
            when (stage) {
                "device" -> assertEquals("URnetwork device could not be created", failure.message)
                "connect" -> assertTrue(failure is InterruptedException)
                "pump" -> assertTrue(failure.cause is IOException)
                "controller" -> assertTrue(failure.message.orEmpty().contains("could not be opened"))
                "subscription" -> assertTrue(failure.message.orEmpty().contains("registration failed"))
            }
            assertEquals(expected, auth.released, stage)
            assertEquals(listOf("tunnel", "route"), events)
        }
    }

    @Test
    fun `monitor distinguishes disconnect from native exception and interruption`() {
        for (cause in listOf(null, IllegalStateException("monitor"), InterruptedException("cancelled"))) {
            connected = { 1 }
            start().use { session ->
                connected = { if (cause == null) 0 else throw cause }
                val exit = session.exitSignal().get(3, TimeUnit.SECONDS)
                when (cause) {
                    null -> assertEquals("URnetwork connection ended unexpectedly", exit.message)
                    is InterruptedException -> assertSame(cause, exit)
                    else -> assertSame(cause, exit.cause)
                }
                connected = { 0 }
                assertFalse(session.isReady())
            }
        }
    }

    @Test
    fun `cleanup retries bridge before native handles and finally routes`() {
        val session = start()
        try {
            tunnelBusy = true
            assertThrows(IllegalStateException::class.java) { session.close() }
            assertEquals(listOf(3L, 6L), auth.released)
            tunnelBusy = false
            busy = 4
            assertThrows(IllegalStateException::class.java) { session.close() }
            assertEquals(0, auth.freeMemoryCalls)
            assertFalse("route" in events)
            busy = 0
            routeBusy = true
            assertThrows(IllegalStateException::class.java) { session.close() }
            assertEquals(listOf(3L, 6L, 5L, 4L, 2L, 1L, 4L), auth.released)
        } finally {
            busy = 0
            routeBusy = false
            tunnelBusy = false
            session.close()
        }
        session.close()
        assertEquals(listOf("tunnel", "tunnel", "route", "route"), events)
    }

    private fun withHost(block: (UrnetworkDesktopHostAdapter) -> Unit) {
        val original = System.getProperty("os.name")
        val adapter = UrnetworkDesktopHostAdapter(
            storage, "1.0",
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    assertEquals(tunnel.name, plan.interfaceName)
                    events += "activate"
                    return route
                }
            },
            UrnetworkTunnelFactory {
                System.setProperty("os.name", original)
                ManagedUrnetworkTunnel(tunnel)
            },
            routePlanFactory = { name, linux ->
                assertFalse(linux)
                RoutePlan(name, tunnelRoutes = listOf("0.0.0.0/1"), bypassRoutes = listOf("192.0.2.1/32"))
            },
            endpointResolver = { if (reject == "dns") throw IOException("offline") else listOf("192.0.2.1") },
            sdkLoader = sdkLoader,
        )
        try {
            System.setProperty("os.name", "Windows")
            block(adapter)
        } finally {
            System.setProperty("os.name", original)
        }
    }

    @Test
    fun `host retains the failed route lease until retry succeeds`() = withHost { host ->
        reject = "controller"
        routeBusy = true
        val error = assertThrows(UrnetworkStartupCleanupException::class.java) { host.start(true) }
        assertTrue(error.cause is IllegalStateException)
        assertEquals("activate", events.first())
        assertEquals("route", events.last())
        val previous = events.toList()
        routeBusy = false
        error.pendingCleanup.close()
        error.pendingCleanup.close()
        assertEquals(previous + "route", events)
    }

    @Test
    fun `host egress retries tunnel cleanup after resolver failure`() = withHost { host ->
        reject = "dns"
        tunnelBusy = true
        val error = assertThrows(UrnetworkStartupCleanupException::class.java) { host.prepareEgressTarget(true) }
        val dnsFailure = error.cause
        assertTrue(dnsFailure is RouteConfigurationException)
        assertEquals("Could not resolve an explicit upstream hostname", dnsFailure?.message)
        assertTrue(dnsFailure?.cause is IOException)
        assertEquals("offline", dnsFailure?.cause?.message)
        assertTrue(dnsFailure?.suppressed?.isNotEmpty() == true)
        tunnelBusy = false
        error.pendingCleanup.close()
        error.pendingCleanup.close()
        assertEquals(listOf("tunnel", "tunnel"), events)
    }

    @Test
    fun `host activates routes until sdk shutdown`() = withHost { host ->
        host.start(true).use {
            assertTrue(it.isReady())
            assertEquals(listOf("activate"), events)
        }
        assertEquals(listOf("activate", "tunnel", "route"), events)
    }

    @Test
    fun `egress delegates route ownership to classifier and reports sdk exit`() = withHost { host ->
        host.prepareEgressTarget(true).use {
            it.start(it.metadata.bypassRoutes)
            assertTrue(it.isReady)
            connected = { 0 }
            assertTrue(it.exitSignal().get(3, TimeUnit.SECONDS) is IOException)
        }
        assertEquals(listOf("tunnel"), events)
    }

    @Test
    fun `chosen location alone cannot start traffic until a provider is connected`() {
        val states = ArrayDeque(listOf("DESTINATION_SET", "CONNECTING", "CONNECTED"))
        val observed = mutableListOf<String>()
        val providerConnected = java.util.concurrent.atomic.AtomicBoolean(false)
        connected = { if (providerConnected.get()) 1 else 0 }
        providerReady = { if (providerConnected.get()) 1 else 0 }
        auth.connectionStatus = {
            synchronized(states) {
                val status = states.removeFirstOrNull() ?: "CONNECTED"
                if (observed.size < 3) {
                    assertTrue(sent.isEmpty(), "packet sent before provider confirmation")
                    observed += status
                }
                if (status == "CONNECTED") providerConnected.set(true)
                status
            }
        }
        val packet = byteArrayOf(0x45, 0, 0, 20)
        outbound.add(packet)
        start().use { session ->
            assertTrue(session.isReady())
            assertEquals(listOf("DESTINATION_SET", "CONNECTING", "CONNECTED"), observed.take(3))
            assertArrayEquals(UrnetworkPacketBatchCodec.encode(listOf(packet)), sent.poll(3, TimeUnit.SECONDS))
        }
        assertEquals(listOf("tunnel", "route"), events)
    }

    @Test
    fun `failed provider selection releases native handles before a fresh retry`() {
        auth.connectionStatus = { "CONNECT_FAILED" }
        val error = assertThrows(IllegalStateException::class.java) { start().close() }
        assertTrue(error.message.orEmpty().contains("provider"))
        assertEquals(listOf(3L, 6L, 5L, 4L, 2L, 1L), auth.released)
        assertEquals(listOf("tunnel", "route"), events)
        auth.connectionStatus = { "CONNECTED" }
        start().use { assertTrue(it.isReady()) }
        assertEquals(listOf("tunnel", "route", "tunnel", "route"), events)
    }

    @Test
    fun `selected location cannot mask a lost provider and a fresh session can recover`() {
        val status = java.util.concurrent.atomic.AtomicReference("CONNECTED")
        auth.connectionStatus = status::get
        for (lost in listOf("CONNECTING", "DESTINATION_SET", "CONNECT_FAILED", "DISCONNECTED")) {
            status.set("CONNECTED")
            providerReady = { 1 }
            start().use { session ->
                assertTrue(session.isReady())
                if (lost == "CONNECTING" && System.getProperty("os.name").startsWith("Linux", true)) {
                    status.set("CONNECTING")
                    assertTrue(session.isReady())
                }
                providerReady = { 0 }
                status.set(lost)
                assertFalse(session.isReady(), lost)
                assertTrue(session.exitSignal().get(3, TimeUnit.SECONDS) is IOException)
                status.set("CONNECTED")
                assertFalse(session.isReady())
                deliver(UrnetworkPacketBatchCodec.encode(listOf(byteArrayOf(1))))
                assertTrue(received.isEmpty())
            }
        }
    }
}
