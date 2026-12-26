package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

@EnabledOnOs(OS.WINDOWS)
class WindowsSharedBrokerPipeNativeTest {
    @Test
    fun `cancelling a real synchronous control read unblocks its owner before handle close`() {
        val native = JnaWindowsNetworkServiceNativeCalls()
        val name = WString("\\\\.\\pipe\\OzeroControlTest-${UUID.randomUUID()}")
        val server = checkNotNull(
            native.kernelPointer(
                "CreateNamedPipeW", arrayOf(name, 3, 0x8, 1, 4096, 4096, 0, Pointer.NULL),
            ),
        )
        require(Pointer.nativeValue(server) != 0L && Pointer.nativeValue(server) != -1L)
        var client: Pointer? = null
        val executor = Executors.newSingleThreadExecutor()
        val clientClosed = AtomicBoolean(false)
        try {
            val clientHandle = checkNotNull(
                native.kernelPointer(
                    "CreateFileW", arrayOf(name, 0xc0000000.toInt(), 0, Pointer.NULL, 3, 0, Pointer.NULL),
                ),
            )
            require(Pointer.nativeValue(clientHandle) != 0L && Pointer.nativeValue(clientHandle) != -1L)
            client = clientHandle
            val connected = native.kernelInt("ConnectNamedPipe", arrayOf(server, Pointer.NULL)) != 0
            assertTrue(connected || native.lastError() == 535)
            val entered = CountDownLatch(1)
            val active = AtomicBoolean(false)
            val root = object : WindowsCancellableBrokerPipe {
                override fun exchange(
                    request: WindowsNetworkBrokerProtocol.Request,
                ): WindowsNetworkBrokerProtocol.Response {
                    val buffer = Memory(1)
                    val count = Memory(4)
                    active.set(true)
                    try {
                        entered.countDown()
                        val result = native.kernelInt("ReadFile", arrayOf(clientHandle, buffer, 1, count, Pointer.NULL))
                        check(result != 0) { "Control read was cancelled" }
                        return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
                    } finally {
                        active.set(false)
                        buffer.close()
                        count.close()
                    }
                }
                override fun cancelPendingIo() {
                    val cancelled = native.kernelInt("CancelIoEx", arrayOf(clientHandle, Pointer.NULL)) != 0
                    check(cancelled || native.lastError() == 1168)
                }
                override fun close() {
                    check(!active.get()) { "Control handle closed before native read returned" }
                    check(native.kernelInt("CloseHandle", arrayOf(clientHandle)) != 0)
                    clientClosed.set(true)
                }
            }
            val shared = WindowsSharedBrokerPipe(root)
            val packet = shared.acquire()
            val network = shared.acquire()
            val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
            val read = executor.submit { network.exchange(request) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            packet.abort()
            assertThrows(ExecutionException::class.java) { read.get(5, TimeUnit.SECONDS) }
            network.close()
            packet.close()
            assertTrue(clientClosed.get())
        } finally {
            native.kernelInt("DisconnectNamedPipe", arrayOf(server))
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            if (!clientClosed.get()) client?.let { native.kernelInt("CloseHandle", arrayOf(it)) }
            native.kernelInt("CloseHandle", arrayOf(server))
        }
    }
}
