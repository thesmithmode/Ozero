package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.WString
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

@EnabledOnOs(OS.WINDOWS)
class WindowsOverlappedPacketIoNativeTest {
    @Test
    fun `both sides can write after both native reads are pending`() {
        val native = JnaWindowsNetworkServiceNativeCalls()
        val name = WString("\\\\.\\pipe\\OzeroPacketTest-${UUID.randomUUID()}")
        val server = checkNotNull(
            native.kernelPointer(
                "CreateNamedPipeW", arrayOf(name, 0x40000003, 0x8, 1, 65_536, 65_536, 0, Pointer.NULL),
            ),
        )
        require(Pointer.nativeValue(server) != 0L && Pointer.nativeValue(server) != -1L)
        var client: Pointer? = null
        var serverIo: WindowsOverlappedPacketIo? = null
        var clientIo: WindowsOverlappedPacketIo? = null
        val executor = Executors.newFixedThreadPool(4)
        try {
            val clientHandle = checkNotNull(
                native.kernelPointer(
                    "CreateFileW", arrayOf(name, 0xc0000000.toInt(), 0, Pointer.NULL, 3, 0x40000000, Pointer.NULL),
                ),
            )
            require(Pointer.nativeValue(clientHandle) != 0L && Pointer.nativeValue(clientHandle) != -1L)
            client = clientHandle
            val readsPending = CountDownLatch(2)
            serverIo = WindowsOverlappedPacketIo(server, native) { if (it == "ReadFile") readsPending.countDown() }
            clientIo = WindowsOverlappedPacketIo(clientHandle, native) {
                if (it == "ReadFile") readsPending.countDown()
            }
            val serverDevice = checkNotNull(serverIo)
            val clientDevice = checkNotNull(clientIo)
            assertTrue(serverDevice.connect())
            val fromClient = executor.submit<ByteArray> {
                ByteArray(1).also { check(serverDevice.read(it, 0, 1, 5_000) == 1) }
            }
            val fromServer = executor.submit<ByteArray> {
                ByteArray(1).also { check(clientDevice.read(it, 0, 1, 5_000) == 1) }
            }
            assertTrue(readsPending.await(5, TimeUnit.SECONDS))
            val writeClient = executor.submit { clientDevice.output.write(byteArrayOf(11)) }
            val writeServer = executor.submit { serverDevice.output.write(byteArrayOf(22)) }
            writeClient.get(5, TimeUnit.SECONDS)
            writeServer.get(5, TimeUnit.SECONDS)
            assertArrayEquals(byteArrayOf(11), fromClient.get(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(22), fromServer.get(5, TimeUnit.SECONDS))
        } finally {
            runCatching { serverIo?.cancel() }
            runCatching { clientIo?.cancel() }
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            runCatching { serverIo?.close() }
            runCatching { clientIo?.close() }
            client?.let { native.kernelInt("CloseHandle", arrayOf(it)) }
            native.kernelInt("CloseHandle", arrayOf(server))
        }
    }
}
