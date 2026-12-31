package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.settings.DesktopLogStore

class UrnetworkDesktopSdkSessionTest {
    @Test
    fun `desktop ABI does not expose device preference loading`() {
        assertFalse(
            UrnetworkNativeApi::class.java.methods.any {
                it.name.contains("device_local_load", ignoreCase = true)
            },
        )
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `provider snapshot gates connecting readiness on current selected destination`() {
        var status = "CONNECTING"
        var connected = true
        var ready = true
        var callsToSnapshot = 0
        val expectedIds = mutableListOf<String>()
        val api = nativeApi(mutableListOf()) { name, args ->
            when (name) {
                "urnet_connect_view_controller_get_connection_status" ->
                    Memory(status.toByteArray().size + 1L).apply { setString(0, status) }
                "urnet_connect_view_controller_get_connected" -> if (connected) 1.toByte() else 0.toByte()
                "urnet_ozero_provider_ready" -> {
                    callsToSnapshot++
                    expectedIds += args[1] as String
                    if (ready) 1.toByte() else 0.toByte()
                }
                else -> null
            }
        }
        val selected = UrnetworkDesktopLocationChoice(
            "11111111-1111-4111-8111-111111111111", "Paris", "city", "FR",
        )
        assertTrue(UrnetworkDesktopSdkSession.hasConnectedProvider(api, 4L, selected, starting = true))
        assertEquals(selected.id, JSONObject(expectedIds.single()).getString("location_id"))
        ready = false
        assertFalse(UrnetworkDesktopSdkSession.hasConnectedProvider(api, 4L, selected, starting = true))
        status = "CONNECTED"
        assertFalse(UrnetworkDesktopSdkSession.hasConnectedProvider(api, 4L, selected))
        ready = true
        connected = false
        val priorCalls = callsToSnapshot
        assertFalse(UrnetworkDesktopSdkSession.hasConnectedProvider(api, 4L, selected))
        assertEquals(priorCalls, callsToSnapshot)
        status = "CONNECT_FAILED"
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopSdkSession.hasConnectedProvider(api, 4L, selected, starting = true)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `provider loss stops the packet bridge and reports a failed session`() {
        val calls = mutableListOf<String>()
        val providerReady = AtomicBoolean(true)
        val api = nativeApi(calls) { name, _ ->
            if (name == "urnet_ozero_provider_ready") {
                if (providerReady.get()) 1.toByte() else 0.toByte()
            } else {
                null
            }
        }
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        val session = newSession(api, bootstrap(), bridge, calls, bridge.start())
        session.use {
            assertTrue(it.isReady())
            providerReady.set(false)
            assertEquals("URnetwork connection ended unexpectedly", it.exitSignal().get(3, TimeUnit.SECONDS).message)
            assertFalse(it.isReady())
            assertFalse(bridge.isHealthy())
        }
        assertEquals("route.close", calls.last())
    }

    @Test
    fun `intentional close does not publish an unexpected monitor failure`() {
        val calls = mutableListOf<String>()
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        val session = newSession(nativeApi(calls), bootstrap(), bridge, calls, bridge.start())
        val exit = session.exitSignal()
        try {
            assertTrue(session.isReady())
            session.close()
            assertFalse(session.isReady())
            assertFalse(exit.isDone)
            session.close()
            assertFalse(exit.isDone)
            assertEquals(1, calls.count { it == "route.close" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `release retry does not close an already closed native handle again`() {
        val calls = mutableListOf<String>()
        var fail = true
        val api = nativeApi(calls) { name, args ->
            if (name == "urnet_release" && args.first() == 4L && fail) 0.toByte() else null
        }
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        var sdkCloses = 0
        val session = newSession(
            api, bootstrap(), bridge, calls, bridge.start(), sdkLease = AutoCloseable { sdkCloses++ },
        )
        assertThrows(IllegalStateException::class.java) { session.close() }
        assertEquals(0, sdkCloses)
        fail = false
        session.close()
        session.close()
        assertEquals(1, sdkCloses)
        assertEquals(1, calls.count { it == "urnet_connect_view_controller_close" })
        assertEquals(1, calls.count { it == "urnet_device_close" })
        assertEquals(1, calls.count { it == "urnet_network_space_close" })
        assertEquals(1, calls.count { it == "urnet_network_space_manager_close" })
        assertEquals(1, calls.count { it == "urnet_connect_view_controller_disconnect" })
    }

    @Test
    fun `service controller release failure retains the device and route until retry`() {
        val calls = mutableListOf<String>()
        var failLocationRelease = true
        val api = nativeApi(calls) { name, args ->
            when (name) {
                "urnet_device_local_open_locations_view_controller" -> 31L
                "urnet_device_local_open_subscription_balance_view_controller" -> 32L
                "urnet_connect_view_controller_get_selected_location" -> Memory(3).apply { setString(0, "{}") }
                "urnet_subscription_balance_view_controller_get_last_fetch_error" -> Memory(1).apply {
                    setString(0, "")
                }
                "urnet_subscription_balance_view_controller_get_is_loaded" -> 0.toByte()
                "urnet_locations_view_controller_filter_locations",
                "urnet_subscription_balance_view_controller_start",
                "urnet_device_local_close_locations_view_controller",
                "urnet_subscription_balance_view_controller_close" -> {
                    calls += name
                    Unit
                }
                "urnet_release" -> if (args.first() == 31L && failLocationRelease) 0.toByte() else null
                else -> null
            }
        }
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        val session = newSession(api, bootstrap(), bridge, calls, bridge.start())
        assertEquals(UrnetworkServiceLoad.LOADING, session.serviceSnapshot("")?.balanceLoad)
        assertThrows(IllegalStateException::class.java) { session.close() }
        assertFalse("urnet_device_close" in calls)
        assertFalse("route.close" in calls)
        assertNull(session.serviceSnapshot(""))
        failLocationRelease = false
        session.close()
        assertEquals(1, calls.count { it == "urnet_device_local_close_locations_view_controller" })
        assertEquals(1, calls.count { it == "urnet_subscription_balance_view_controller_close" })
        assertTrue(calls.indexOf("urnet_release:31") < calls.indexOf("urnet_device_close"))
        assertTrue(calls.indexOf("urnet_release:32") < calls.indexOf("urnet_device_close"))
        assertEquals(1, calls.count { it == "route.close" })
    }

    @Test
    fun `manager release retry never deactivates the closed manager`() {
        val calls = mutableListOf<String>()
        var fail = true
        val api = nativeApi(calls) { name, args ->
            if (name == "urnet_release" && args.first() == 1L && fail) 0.toByte() else null
        }
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        val session = newSession(api, bootstrap(), bridge, calls, bridge.start())
        assertThrows(IllegalStateException::class.java) { session.close() }
        fail = false
        session.close()
        assertEquals(1, calls.count { it == "urnet_network_space_manager_set_active_network_space" })
        assertEquals(1, calls.count { it == "urnet_network_space_manager_close" })
    }

    @Test
    fun `SDK ownership release is retried after failure without repeating route cleanup`() {
        val calls = mutableListOf<String>()
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        var attempts = 0
        val session = newSession(
            nativeApi(calls), bootstrap(), bridge, calls, bridge.start(),
            sdkLease = AutoCloseable {
                attempts++
                if (attempts == 1) throw IOException("SDK lease")
            },
        )
        assertThrows(IllegalStateException::class.java) { session.close() }
        assertEquals(1, calls.count { it == "route.close" })
        session.close()
        session.close()
        assertEquals(2, attempts)
        assertEquals(1, calls.count { it == "route.close" })
    }

    @Test
    fun `failed provide disable allows route cleanup and retains SDK ownership until retry`() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("provide disable")
        val api = nativeApi(calls) { name, args ->
            if (name == "urnet_ozero_set_providing") {
                assertEquals(listOf<Any>(3L, 0.toByte()), args.toList())
                throw failure
            }
            null
        }
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        var sdkCloses = 0
        val session = newSession(
            api, bootstrap(), bridge, calls, bridge.start(), sdkLease = AutoCloseable { sdkCloses++ },
        )

        assertSame(failure, assertThrows(IllegalStateException::class.java) { session.close() }.cause)
        assertEquals(listOf("urnet_free_memory", "route.close"), calls.takeLast(2))
        assertEquals(0, sdkCloses)

        session.close()
        assertEquals(1, sdkCloses)
        assertEquals(1, calls.count { it == "route.close" })
    }

    @Test
    fun `ready session closes native handles before releasing route lease and is idempotent`() {
        val calls = mutableListOf<String>()
        val api = nativeApi(calls)
        val tunnel = TestTunnel()
        val bridge = UrnetworkPacketTunnelBridge(tunnel, TestPacketPort())
        bridge.start()
        val bootstrap = bootstrap()
        var sdkCloses = 0
        val session = newSession(
            api,
            bootstrap,
            bridge,
            calls,
            sdkLease = AutoCloseable {
                assertEquals("route.close", calls.last())
                sdkCloses++
            },
        )

        assertTrue(session.isReady())
        bridge.stopPumping()
        assertFalse(session.isReady())
        session.close()
        session.close()
        assertEquals(1, sdkCloses)

        assertEquals(
            listOf(
                "urnet_connect_view_controller_disconnect",
                "urnet_connect_view_controller_close",
                "urnet_release:4",
                "urnet_device_close",
                "urnet_release:3",
                "urnet_network_space_manager_set_active_network_space",
                "urnet_network_space_close",
                "urnet_release:2",
                "urnet_network_space_manager_close",
                "urnet_release:1",
                "urnet_free_memory",
                "route.close",
            ),
            calls,
        )
        assertTrue(tunnel.closed)
    }

    private fun bootstrap(): UrnetworkDesktopAuthBootstrapper.BootstrapResult {
        val config = (
            UrnetworkDesktopSessionConfig.validate(
                JSONObject()
                    .put("clientJwt", "jwt.test-value")
                    .put("networkSpaceJson", "{\"key\":{\"host_name\":\"node.example\"},\"values\":{}}")
                    .put("instanceId", "instance-42")
                    .put("appVersion", "1.2.3")
                    .toString(),
            ) as UrnetworkDesktopSessionConfig.Validation.Ready
            ).config
        return UrnetworkDesktopAuthBootstrapper.BootstrapResult(1L, 2L, config)
    }

    private fun newSession(
        api: UrnetworkNativeApi,
        bootstrap: UrnetworkDesktopAuthBootstrapper.BootstrapResult,
        bridge: UrnetworkPacketTunnelBridge,
        calls: MutableList<String>,
        pump: CompletableFuture<Throwable> = CompletableFuture(),
        policy: () -> Boolean = { false },
        sdkLease: AutoCloseable = AutoCloseable {},
        lease: AutoCloseable = AutoCloseable { calls += "route.close" },
    ): UrnetworkDesktopSdkSession {
        val constructor = UrnetworkDesktopSdkSession::class.java.declaredConstructors.single {
            it.parameterCount == 12
        }
        constructor.isAccessible = true
        return (
            constructor.newInstance(
                api,
                bootstrap,
                3L,
                4L,
                bridge,
                pump,
                lease,
                null,
                policy,
                100L,
                15_000L,
                sdkLease,
            ) as UrnetworkDesktopSdkSession
            ).also { it.startMonitoring() }
    }

    private fun nativeApi(
        calls: MutableList<String>,
        intercept: (String, Array<out Any?>) -> Any? = { _, _ -> null },
    ): UrnetworkNativeApi =
        java.lang.reflect.Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            intercept(method.name, args ?: emptyArray()) ?: when (method.name) {
                "urnet_connect_view_controller_get_connected" -> 1.toByte()
                "urnet_connect_view_controller_get_connection_status" -> Memory(10).apply { setString(0, "CONNECTED") }
                "urnet_ozero_provider_ready" -> 1.toByte()
                "urnet_ozero_set_providing" -> 1.toByte()
                "urnet_free_string" -> (args?.first() as Memory).close()
                "urnet_release" -> {
                    calls += "urnet_release:${args?.get(0)}"
                    1.toByte()
                }
                "urnet_free_memory", "urnet_connect_view_controller_disconnect",
                "urnet_connect_view_controller_close", "urnet_device_close",
                "urnet_network_space_manager_set_active_network_space", "urnet_network_space_close",
                "urnet_network_space_manager_close" -> {
                    calls += method.name
                    null
                }
                else -> error("Unexpected native API call: ${method.name}")
            }
        } as UrnetworkNativeApi

    private class TestTunnel : PacketTunnelDevice {
        override val name = "test"
        var closed = false

        override fun readPacket(): ByteArray? = null
        override fun writePacket(packet: ByteArray) = Unit
        override fun close() {
            closed = true
        }
    }

    private class TestPacketPort : UrnetworkPacketBatchPort {
        override fun send(batch: ByteArray): Int = UrnetworkPacketBatchCodec.decode(batch).size
        override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable = AutoCloseable { }
    }

    @Test
    fun `cleanup retains failed handles and aggregates errors before releasing routes`() {
        val calls = mutableListOf<String>()
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        val first = IllegalStateException("disconnect")
        val second = IllegalStateException("deactivate")
        var fail = true
        val api = nativeApi(calls) { name, _ ->
            if (fail) {
                when (name) {
                    "urnet_connect_view_controller_disconnect" -> throw first
                    "urnet_network_space_manager_set_active_network_space" -> throw second
                    "urnet_release" -> return@nativeApi 0.toByte()
                }
            }
            null
        }
        val session = newSession(api, bootstrap(), bridge, calls, bridge.start())
        val error = assertThrows(IllegalStateException::class.java) { session.close() }
        assertSame(first, error.cause)
        assertEquals(
            listOf(
                "URnetwork SDK handle release failed",
                "URnetwork device handle release failed",
                "deactivate",
                "URnetwork SDK handle release failed",
                "URnetwork SDK handle release failed",
            ),
            first.suppressed.map { it.message },
        )
        assertSame(second, first.suppressed[2])
        assertFalse(session.isReady())
        assertFalse("urnet_free_memory" in calls)
        assertFalse("route.close" in calls)
        fail = false
        session.close()
        session.close()
        assertEquals(listOf(4, 3, 2, 1).map { "urnet_release:$it" }, calls.filter { it.startsWith("urnet_release:") })
        assertEquals(listOf("urnet_free_memory", "route.close"), calls.takeLast(2))
    }

    @Test
    fun `retries skip released handles and defer route cleanup until memory release succeeds`() {
        for (stage in listOf(
            "urnet_connect_view_controller_close", "urnet_device_close", "urnet_network_space_close",
            "urnet_network_space_manager_close", "urnet_network_space_manager_set_active_network_space",
            "urnet_free_memory", "route.close",
        )) {
            val calls = mutableListOf<String>()
            val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
            val fault = IllegalStateException(stage)
            var fail = true
            val api = nativeApi(calls) { name, _ ->
                if (fail && stage == name) throw fault
                null
            }
            val session = newSession(api, bootstrap(), bridge, calls, bridge.start()) {
                if (fail && stage == "route.close") throw fault
                calls += "route.close"
            }
            assertSame(fault, assertThrows(IllegalStateException::class.java) { session.close() }.cause)
            assertFalse("route.close" in calls)
            fail = false
            session.close()
            session.close()
            assertEquals((1..4).map { "urnet_release:$it" }, calls.filter { it.startsWith("urnet_release:") }.sorted())
            assertEquals(1, calls.count { it == "route.close" })
            assertEquals("route.close", calls.last())
        }
    }

    @Test
    fun `failed unsubscribe keeps tunnel and native ownership until a successful retry`() {
        val calls = mutableListOf<String>()
        val tunnel = TestTunnel()
        var attempts = 0
        val bridge = UrnetworkPacketTunnelBridge(
            tunnel,
            object : UrnetworkPacketBatchPort {
                override fun send(batch: ByteArray) = 0
                override fun subscribe(onBatch: (ByteArray) -> Unit) = AutoCloseable {
                    if (++attempts == 1) throw IOException("unsubscribe")
                }
            }
        )
        val session = newSession(nativeApi(calls), bootstrap(), bridge, calls, bridge.start())
        val error = assertThrows(IllegalStateException::class.java) { session.close() }
        assertEquals("URnetwork packet bridge cleanup failed", error.message)
        assertFalse(tunnel.closed)
        assertTrue(calls.isEmpty())
        session.close()
        assertTrue(tunnel.closed)
        assertEquals(2, attempts)
        assertEquals("route.close", calls.last())
    }

    @Test
    fun `packet bridge failure exposes only its category`(@TempDir directory: Path) {
        val calls = mutableListOf<String>()
        val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
        val pump = bridge.start()
        val bridgeFailure = IOException("person@example.com private-marker")
        val disableFailure = IllegalStateException("person@example.com suppressed-private-marker")
        assertTrue(pump.complete(bridgeFailure))
        val failDisable = AtomicBoolean(true)
        val api = nativeApi(calls) { name, _ ->
            if (name == "urnet_ozero_set_providing" && failDisable.compareAndSet(true, false)) {
                throw disableFailure
            }
            null
        }
        val session = newSession(api, bootstrap(), bridge, calls, pump)
        session.use {
            val failure = it.exitSignal().get(3, TimeUnit.SECONDS)
            assertEquals("URnetwork packet path failed", failure.message)
            assertNull(failure.cause)
            assertSame(bridgeFailure, (failure as UrnetworkSessionFailure).original)
            assertEquals("URnetwork provide mode failed", failure.suppressed.single().message)
            assertNull(failure.suppressed.single().cause)
            assertSame(disableFailure, (failure.suppressed.single() as UrnetworkSessionFailure).original)
            assertFalse(failure.toString().contains("private-marker"))
            assertFalse(failure.suppressed.single().toString().contains("private-marker"))
            val file = directory.resolve("desktop.log")
            DesktopLogStore(file).appendFailure("URnetwork", "URnetwork connection failed", failure)
            val journal = Files.readString(file)
            assertTrue(journal.contains("URnetwork packet path failed"))
            assertFalse(journal.contains("person@example.com"))
            assertFalse(journal.contains("private-marker"))
            assertTrue(journal.contains("URnetwork provide mode failed"))
        }
    }

    @Test
    fun `monitor distinguishes disconnected device packet failure and failed status query`() {
        for (mode in listOf("device", "pump", "status")) {
            val calls = mutableListOf<String>()
            val fault = IllegalStateException(mode)
            val api = nativeApi(calls) { name, _ ->
                if (name != "urnet_connect_view_controller_get_connected") return@nativeApi null
                if (mode == "status") throw fault
                0.toByte()
            }
            val bridge = UrnetworkPacketTunnelBridge(TestTunnel(), TestPacketPort())
            val pump = bridge.start()
            if (mode == "pump") assertTrue(pump.complete(fault))
            val session = newSession(api, bootstrap(), bridge, calls, pump)
            session.use {
                val failure = it.exitSignal().get(3, TimeUnit.SECONDS)
                when (mode) {
                    "pump" -> {
                        assertEquals("URnetwork packet path failed", failure.message)
                        assertSame(fault, (failure as UrnetworkSessionFailure).original)
                    }
                    "device" -> assertEquals("URnetwork connection ended unexpectedly", failure.message)
                    "status" -> {
                        assertEquals("URnetwork session monitor failed", failure.message)
                        assertSame(fault, failure.cause)
                    }
                }
            }
            assertFalse(session.isReady())
            assertEquals("route.close", calls.last())
        }
    }

    @Test
    fun `native packet port bounds callback memory and isolates a failing subscriber`() {
        var handle = 0L
        var releaseAttempts = 0
        var callback: UrnetworkNativeApi.PacketBatchCallback? = null
        val calls = mutableListOf<String>()
        val bytes = byteArrayOf(9, 0, -1, 5)
        val api = nativeApi(calls) { name, args ->
            when (name) {
                "urnet_device_local_send_packet_batch" -> {
                    assertEquals(3L, args[0])
                    assertArrayEquals(bytes, (args[1] as Pointer).getByteArray(0L, args[2] as Int))
                    2L
                }
                "urnet_device_local_add_receive_packet_batch" -> {
                    callback = args[1] as UrnetworkNativeApi.PacketBatchCallback
                    handle
                }
                "urnet_sub_close" -> {
                    calls += "close:${args[0]}"
                    Unit
                }
                "urnet_release" -> {
                    calls += "release:${args[0]}"
                    if (++releaseAttempts == 1) 0.toByte() else 1.toByte()
                }
                else -> error(name)
            }
        }
        val constructor = Class.forName("ru.ozero.desktop.engines.urnetwork.NativePacketBatchPort")
            .declaredConstructors.single().apply { isAccessible = true }
        val port = constructor.newInstance(api, 3L) as UrnetworkPacketBatchPort
        assertEquals(2, port.send(bytes))
        assertThrows(IllegalStateException::class.java) { port.subscribe {} }
        handle = 99L
        val delivered = mutableListOf<ByteArray>()
        val subscription = port.subscribe {
            delivered += it
            if (delivered.size == 1) throw IOException("consumer")
        }
        Memory(bytes.size.toLong()).use { source ->
            source.write(0, bytes, 0, bytes.size)
            val receive = checkNotNull(callback)
            receive.invoke(null, null, 1)
            for (size in listOf(-1, 0, 4 * 1024 * 1024 + 1)) receive.invoke(null, source, size)
            assertTrue(delivered.isEmpty())
            receive.invoke(null, source, bytes.size)
            source.clear()
            receive.invoke(null, source, 1)
        }
        assertEquals(2, delivered.size)
        assertArrayEquals(bytes, delivered.first())
        assertArrayEquals(byteArrayOf(0), delivered.last())
        val error = assertThrows(IllegalStateException::class.java) { subscription.close() }
        assertEquals("URnetwork packet callback cleanup failed", error.message)
        assertEquals(listOf("close:99", "release:99"), calls)
        subscription.close()
        subscription.close()
        assertEquals(listOf("close:99", "release:99", "release:99"), calls)
    }
}
