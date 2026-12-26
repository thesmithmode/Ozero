package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsOverlappedPacketIoTest {
    @Test
    fun `pending read does not block write and cancel forbids all subsequent I O`() {
        val native = NativeFake()
        val pending = CountDownLatch(1)
        val io = WindowsOverlappedPacketIo(Pointer.createConstant(50), native) {
            if (it == "ReadFile") pending.countDown()
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val read = executor.submit<Int> { io.read(ByteArray(1), 0, 1, 5_000) }
            assertTrue(pending.await(5, TimeUnit.SECONDS))
            io.output.write(byteArrayOf(1, 2, 3))
            assertEquals(1, native.writeCalls)
            io.cancel()
            assertEquals(-1, read.get(5, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { io.output.write(byteArrayOf(9)) }
            assertEquals(1, native.writeCalls)
            io.close()
            assertEquals(2, native.closedEvents)
        } finally {
            runCatching(io::cancel)
            native.completeRead.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            runCatching(io::close)
        }
    }

    @Test
    fun `timed out read cancels and drains its native operation before reuse`() {
        val native = NativeFake().apply { timeout = true }
        val io = WindowsOverlappedPacketIo(Pointer.createConstant(50), native)
        try {
            assertThrows(SocketTimeoutException::class.java) { io.read(ByteArray(1), 0, 1, 20) }
            assertEquals(1, native.individualCancels)
            assertEquals(1, native.drains)
        } finally {
            io.cancel()
            io.close()
        }
    }

    private class NativeFake : WindowsNetworkServiceNativeCalls {
        val completeRead = CountDownLatch(1)
        var timeout = false
        var writeCalls = 0
        var individualCancels = 0
        var drains = 0
        var closedEvents = 0
        private var events = 0
        private var readOverlap: Pointer? = null
        private var writeOverlap: Pointer? = null
        private var written = 0
        private val errorsByThread = ThreadLocal.withInitial { 0 }

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "ResetEvent" -> 1
            "ReadFile" -> {
                readOverlap = arguments[4] as Pointer
                errorsByThread.set(997)
                0
            }
            "WriteFile" -> {
                writeCalls++
                written = arguments[2] as Int
                writeOverlap = arguments[4] as Pointer
                1
            }
            "WaitForSingleObject" -> {
                if (timeout) {
                    258
                } else {
                    check(completeRead.await(5, TimeUnit.SECONDS))
                    0
                }
            }
            "CancelIoEx" -> {
                val operation = arguments[1] as? Pointer
                if (operation != null && Pointer.nativeValue(operation) != 0L) individualCancels++
                completeRead.countDown()
                1
            }
            "GetOverlappedResult" -> {
                when (arguments[1]) {
                    writeOverlap -> {
                        (arguments[2] as Pointer).setInt(0, written)
                        1
                    }
                    readOverlap -> {
                        if (arguments[3] == 1) drains++
                        errorsByThread.set(995)
                        0
                    }
                    else -> throw IOException("Unknown OVERLAPPED")
                }
            }
            "CloseHandle" -> {
                closedEvents++
                1
            }
            else -> error("Unexpected call: $name")
        }

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? {
            check(name == "CreateEventW")
            return Pointer.createConstant((100 + events++).toLong())
        }
        override fun advapiInt(name: String, arguments: Array<out Any?>): Int = error("Unexpected call: $name")
        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? = error("Unexpected call: $name")
        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error("Unexpected call: $name")
        override fun lastError(): Int = errorsByThread.get()
    }
}
