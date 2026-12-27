package ru.ozero.desktop.engines.urnetwork

import java.lang.reflect.Proxy
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UrnetworkRelayDeviceFactoryTest {
    @TempDir
    lateinit var storage: Path

    @Test
    fun `failed disable still closes device and releases dependent resources`() {
        val native = FakeNative()
        val device = factory(native).open()
        native.failDisable = true

        assertThrows(IllegalStateException::class.java) { device.close() }
        assertEquals(
            listOf(
                "disable", "close:3", "release:3", "deactivate", "close:2", "release:2", "close:1", "release:1", "free",
            ),
            native.events.drop(1),
        )
        device.close()
        assertEquals(2, native.events.count { it == "disable" })
        assertEquals(1, native.events.count { it == "release:3" })
    }

    @Test
    fun `failed release retries without invoking closed device`() {
        val native = FakeNative()
        val device = factory(native).open()
        native.failDisable = true
        native.failDeviceRelease = true

        assertThrows(IllegalStateException::class.java) { device.close() }
        assertEquals(listOf("disable", "close:3", "release:3"), native.events.drop(1))
        native.failDeviceRelease = false
        assertThrows(IllegalStateException::class.java) { device.close() }
        device.close()
        assertEquals(2, native.events.count { it == "disable" })
        assertEquals(1, native.events.count { it == "close:3" })
        assertEquals(2, native.events.count { it == "release:3" })
        assertEquals("free", native.events.last())
    }

    @Test
    fun `failed initial disable still closes and releases device`() {
        val native = FakeNative().apply { failDisable = true }
        val failure = assertThrows(UrnetworkStartupCleanupException::class.java) { factory(native).open() }
        failure.pendingCleanup.close()
        assertEquals(
            listOf(
                "disable", "disable", "close:3", "release:3", "deactivate", "close:2", "release:2",
                "close:1", "release:1", "free",
            ),
            native.events,
        )
    }

    private fun factory(native: FakeNative): UrnetworkRelayDeviceFactory {
        val payload = JSONObject().put("clientJwt", "test-jwt")
            .put("networkSpaceJson", "{\"key\":{\"host_name\":\"node.example\"},\"values\":{}}")
            .put("instanceId", "instance-42").put("appVersion", "1.2.3")
        val config = (
            UrnetworkDesktopSessionConfig.validate(payload.toString()) as
                UrnetworkDesktopSessionConfig.Validation.Ready
            ).config
        return UrnetworkRelayDeviceFactory(
            storage, "1.2.3", { UrnetworkNativeLibrary.Loaded(native.api, "test") },
            { _, _, _ -> UrnetworkDesktopAuthBootstrapper.BootstrapResult(1L, 2L, config) },
        )
    }

    private class FakeNative {
        val events = mutableListOf<String>()
        var failDisable = false
        var failDeviceRelease = false
        val api: UrnetworkNativeApi = Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader, arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_new_device_local_with_defaults" -> 3L
                "urnet_ozero_set_providing" -> {
                    events += "disable"
                    if (failDisable) 0.toByte() else 1.toByte()
                }
                "urnet_device_close", "urnet_network_space_close", "urnet_network_space_manager_close" -> {
                    events += "close:${args[0]}"
                    null
                }
                "urnet_release" -> {
                    val handle = args[0] as Long
                    events += "release:$handle"
                    if (handle == 3L && failDeviceRelease) 0.toByte() else 1.toByte()
                }
                "urnet_network_space_manager_set_active_network_space" -> {
                    events += "deactivate"
                    null
                }
                "urnet_free_memory" -> {
                    events += "free"
                    null
                }
                else -> error("Unexpected native call: ${method.name}")
            }
        } as UrnetworkNativeApi
    }
}
