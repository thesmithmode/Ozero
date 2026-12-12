package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsGuardEnumerationCleanupTest {
    private val events = mutableListOf<String>()
    private val enumeration = Pointer(11)
    private val records = Pointer(12)
    private var returnHandle = true
    private var readFailure: Throwable? = null
    private var freeFailure: Throwable? = null
    private var destroyStatus = 0
    private val native = object : WindowsEgressGuard.WfpNativeApi {
        override fun fwpm(name: String, vararg args: Any?): Int {
            when (name) {
                "FwpmEngineOpen0" -> (args.last() as Pointer).setPointer(0, Pointer(10))
                "FwpmFilterCreateEnumHandle0" -> {
                    if (returnHandle) (args.last() as Pointer).setPointer(0, enumeration)
                }
                "FwpmFilterEnum0" -> {
                    events += "read"
                    assertEquals(enumeration, args[1])
                    readFailure?.let { throw it }
                    (args[3] as Pointer).setPointer(0, records)
                    (args[4] as Pointer).setInt(0, 1)
                }
                "FwpmFilterDestroyEnumHandle0" -> {
                    events += "destroy"
                    assertEquals(enumeration, args[1])
                    return destroyStatus
                }
                "FwpmEngineClose0" -> events += "close"
                else -> throw AssertionError(name)
            }
            return 0
        }

        override fun fwpmVoid(name: String, vararg args: Any?) {
            assertEquals("FwpmFreeMemory0", name)
            assertEquals(records, (args.single() as Pointer).getPointer(0))
            events += "free"
            freeFailure?.let { throw it }
        }
    }

    @Test
    fun successfulCallWithoutHandleDoesNotReadOrDestroyAnUnknownEnumeration() {
        returnHandle = false
        val failure = assertThrows(WindowsEgressGuardException::class.java) {
            WindowsEgressGuard.WfpEngine(api = native).use { it.hasProviderFilters() }
        }
        assertTrue(failure.message.orEmpty().contains("empty handle"))
        assertEquals(listOf("close"), events)
    }

    @Test
    fun memoryReleaseFailureStillDestroysEnumerationBeforeClosingEngine() {
        freeFailure = IOException("release interrupted")
        val thrown = assertThrows(IOException::class.java) {
            WindowsEgressGuard.WfpEngine(api = native).use { it.hasProviderFilters() }
        }
        assertSame(freeFailure, thrown)
        assertEquals(listOf("read", "free", "destroy", "close"), events)
    }

    @Test
    fun cancellationRemainsPrimaryWhenEnumerationCleanupAlsoFails() {
        readFailure = CancellationException("stopping")
        destroyStatus = 5
        WindowsEgressGuard.WfpEngine(api = native).use { engine ->
            val thrown = assertThrows(CancellationException::class.java) { engine.hasProviderFilters() }
            assertSame(readFailure, thrown)
            assertTrue(thrown.suppressed.single().message.orEmpty().contains("FwpmFilterDestroyEnumHandle0"))
            assertEquals(listOf("read", "destroy"), events)
            readFailure = null
            destroyStatus = 0
            assertTrue(engine.hasProviderFilters())
        }
        assertEquals(listOf("read", "destroy", "read", "free", "destroy", "close"), events)
    }

    @Test
    fun twoCleanupFailuresKeepTheFirstFailureAndCloseTheEngineOnce() {
        freeFailure = IOException("free")
        destroyStatus = 6
        val error = assertThrows(IOException::class.java) {
            WindowsEgressGuard.WfpEngine(api = native).use { it.hasProviderFilters() }
        }
        assertSame(freeFailure, error)
        assertTrue(error.suppressed.single().message.orEmpty().contains("0x6"))
        assertEquals(listOf("read", "free", "destroy", "close"), events)
    }
}
