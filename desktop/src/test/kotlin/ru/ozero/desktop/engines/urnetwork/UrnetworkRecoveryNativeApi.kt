package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.util.concurrent.LinkedBlockingQueue
import org.junit.jupiter.api.Assertions.assertEquals

internal class UrnetworkRecoveryNativeApi(private val auth: UrnetworkDesktopAuthBootstrapperTest.FakeNative) :
    UrnetworkNativeApi by auth.api {
    val sent = LinkedBlockingQueue<ByteArray>()
    var reject = ""
    var busy = 0L
    val provideCalls = LinkedBlockingQueue<Byte>()

    @Volatile
    var provideResult: (Byte) -> Byte = { 1 }
    lateinit var callback: UrnetworkNativeApi.PacketBatchCallback

    @Volatile
    var connected: () -> Byte = { 1 }

    @Volatile
    var providerReady: () -> Byte = { 1 }

    private val deviceError = Memory(32).apply { setString(0, "offline") }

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
        this.callback = callback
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

    override fun urnet_ozero_set_providing(device: Long, enabled: Byte): Byte {
        provideCalls.add(enabled)
        return provideResult(enabled)
    }

    override fun urnet_release(handle: Long): Byte {
        auth.released += handle
        return if (handle == busy) 0 else 1
    }

    fun deliver(batch: ByteArray) {
        Memory(batch.size.toLong()).use {
            it.write(0, batch, 0, batch.size)
            callback.invoke(null, it, batch.size)
        }
    }
}
