package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.Memory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WindowsAutoOwnerTest {
    private val caller = WindowsPipeCaller(
        "S-1-5-21-12-34-56-1001", 3, 812, local = true,
        processCreationTime100ns = 123456L,
    )

    @Test
    fun `process handle stays open while owner is alive and detects exit`() {
        val native = Calls()
        val owner = WindowsAutoOwnerHandle.open(caller, native)
        assertEquals(0x00101000, native.access)
        assertEquals(caller.processId, native.processId)
        assertFalse(owner.hasExited())
        native.waitResult = 0
        assertTrue(owner.hasExited())
        assertEquals(0, native.closes)
        owner.close()
        owner.close()
        assertEquals(1, native.closes)
    }

    @Test
    fun `owner status errors do not look like process exit and handle close can retry`() {
        val native = Calls()
        val owner = WindowsAutoOwnerHandle.open(caller, native)
        native.waitResult = -1
        assertThrows(IOException::class.java) { owner.hasExited() }
        native.closeResult = 0
        assertThrows(IOException::class.java) { owner.close() }
        native.closeResult = 1
        owner.close()
        assertEquals(2, native.closes)
    }

    @Test
    fun `closing the owner terminates its watcher`() {
        val observed = CountDownLatch(1)
        val watcher = AtomicReference<Thread>()
        val native = Calls()
        val owner = WindowsAutoOwnerHandle.open(caller, native)
        native.onWait = {
            watcher.set(Thread.currentThread())
            observed.countDown()
        }
        owner.watch { error("a live owner must not be reported as exited") }
        assertTrue(observed.await(2, TimeUnit.SECONDS))
        owner.close()
        watcher.get().join(2_000)
        assertFalse(watcher.get().isAlive)
    }

    @Test
    fun `process handle must match the creation time authenticated by pipe`() {
        val recycled = Calls().apply { creationTime = 123457L }
        assertThrows(IllegalStateException::class.java) { WindowsAutoOwnerHandle.open(caller, recycled) }
        assertEquals(1, recycled.closes)
        val missing = Calls()
        assertThrows(IllegalArgumentException::class.java) {
            WindowsAutoOwnerHandle.open(caller.copy(processCreationTime100ns = null), missing)
        }
        assertEquals(0, missing.closes)
        val unavailable = Calls().apply { processTimesResult = 0 }
        assertThrows(IOException::class.java) { WindowsAutoOwnerHandle.open(caller, unavailable) }
        assertEquals(1, unavailable.closes)
    }

    private class Calls : WindowsNetworkServiceNativeCalls {
        var waitResult = 258
        var closeResult = 1
        var closes = 0
        var access = 0
        var processId = 0
        var onWait: (() -> Unit)? = null
        var creationTime = 123456L
        var processTimesResult = 1
        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer {
            assertEquals("OpenProcess", name)
            access = arguments[0] as Int
            processId = arguments[2] as Int
            return Pointer.createConstant(42)
        }
        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "WaitForSingleObject" -> {
                onWait?.invoke()
                waitResult
            }
            "GetProcessTimes" -> {
                (arguments[1] as Memory).setLong(0, creationTime)
                processTimesResult
            }
            "CloseHandle" -> {
                closes++
                closeResult
            }
            else -> error("unexpected native call: $name")
        }
        override fun advapiInt(name: String, arguments: Array<out Any?>): Int = error("not used")
        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? = error("not used")
        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error("not used")
        override fun lastError(): Int = error("not used")
    }
}
