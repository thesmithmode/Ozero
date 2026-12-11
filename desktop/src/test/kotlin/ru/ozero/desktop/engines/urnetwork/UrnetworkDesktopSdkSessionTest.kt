package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkDesktopSdkSessionTest {
    @Test
    fun `ready session closes native handles before releasing route lease and is idempotent`() {
        val calls = mutableListOf<String>()
        val api = nativeApi(calls)
        val tunnel = TestTunnel()
        val bridge = UrnetworkPacketTunnelBridge(tunnel, TestPacketPort())
        bridge.start()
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
        val bootstrap = UrnetworkDesktopAuthBootstrapper.BootstrapResult(1L, 2L, config)
        val session = newSession(api, bootstrap, bridge, calls)

        assertTrue(session.isReady())
        session.close()
        session.close()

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

    private fun newSession(
        api: UrnetworkNativeApi,
        bootstrap: UrnetworkDesktopAuthBootstrapper.BootstrapResult,
        bridge: UrnetworkPacketTunnelBridge,
        calls: MutableList<String>,
    ): UrnetworkDesktopSdkSession {
        val constructor = UrnetworkDesktopSdkSession::class.java.declaredConstructors.single {
            it.parameterCount == 7
        }
        constructor.isAccessible = true
        return constructor.newInstance(
            api,
            bootstrap,
            3L,
            4L,
            bridge,
            CompletableFuture<Throwable>(),
            AutoCloseable { calls += "route.close" },
        ) as UrnetworkDesktopSdkSession
    }

    private fun nativeApi(calls: MutableList<String>): UrnetworkNativeApi =
        java.lang.reflect.Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_connect_view_controller_get_connected" -> 1.toByte()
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
}
