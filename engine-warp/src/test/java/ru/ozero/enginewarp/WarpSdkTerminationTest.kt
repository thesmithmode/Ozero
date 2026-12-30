package ru.ozero.enginewarp

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WarpSdkTerminationTest {
    @TempDir lateinit var directory: File
    private val runtime = mockk<AwgRuntime>(relaxed = true)
    private val bridge = RealWarpSdkBridge(runtime)
    private val ini = "[Interface]\n[Peer]"

    private suspend fun start() = bridge.startProxy("wg", ini, directory.path, 2080) { true }

    @Test
    fun terminationBeforeProxyStartReturnsRejectsStaleHandleAndAllowsRetry() = runBlocking {
        every { runtime.startProxy(any(), any(), any(), any(), any()) } answers {
            bridge.forceTerminate()
            0
        }
        val failed = assertIs<WarpSdkBridge.ProxyResult.Failed>(start())
        assertEquals("WARP runtime terminated during proxy start", failed.reason)
        assertFalse(bridge.isRunning())
        verify(exactly = 1) { runtime.forceTerminate() }
        verify(exactly = 0) { runtime.stopProxy() }

        every { runtime.startProxy(any(), any(), any(), any(), any()) } returns 1
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        assertTrue(bridge.isRunning())
        bridge.stopProxy()
        assertFalse(bridge.isRunning())
        verify(exactly = 1) { runtime.stopProxy() }
    }

    @Test
    fun startupAndBothCleanupErrorsStillCloseRuntimeAndPreserveFirstFailure() = runBlocking {
        every { runtime.startProxy(any(), any(), any(), any(), any()) } throws IOException()
        every { runtime.resetProxyGlobals() } throws IllegalStateException("reset")
        every { runtime.stopProxy() } throws IllegalStateException("stop")
        val failed = assertIs<WarpSdkBridge.ProxyResult.Failed>(start())
        assertEquals("awgStartProxy failed: IOException", failed.reason)
        assertFalse(bridge.isRunning())
        verifyOrder {
            runtime.resetProxyGlobals()
            runtime.stopProxy()
            runtime.close()
        }
    }

    @Test
    fun failedStaleProxyCleanupDoesNotLoseOwnershipOfReplacement() = runBlocking {
        every { runtime.startProxy(any(), any(), any(), any(), any()) } returnsMany listOf(0, 1)
        every { runtime.stopProxy() } throws IOException("already stopped")
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        assertTrue(bridge.isRunning())
        verify(exactly = 0) { runtime.close() }

        bridge.stopProxy()
        assertFalse(bridge.isRunning())
        verify(exactly = 2) { runtime.resetProxyGlobals() }
        verify(exactly = 2) { runtime.stopProxy() }
        verify(exactly = 1) { runtime.close() }
        assertFalse(bridge.isStopConfirmed())
    }

    @Test
    fun protectionCancellationEscapesAndNextAttachCanOwnTheTunnel() = runBlocking {
        every { runtime.turnOnAndGetSockets(any(), any(), any(), any()) } returns AwgTurnOnResult(0, 31, -1)
        val cancelled = assertFailsWith<CancellationException> {
            bridge.attachTun("wg", 32, ini, directory.path) { throw CancellationException("stopped") }
        }
        assertEquals("stopped", cancelled.message)
        assertFalse(bridge.isRunning())
        bridge.forceTerminate()

        val protectedDescriptors = mutableListOf<Int>()
        val result = bridge.attachTun("wg", 33, ini, directory.path) { protectedDescriptors.add(it) }
        assertEquals(WarpSdkBridge.AttachResult.Success, result)
        every { runtime.getSocketV4(0) } throws IOException("lost IPv4")
        every { runtime.getSocketV6(0) } returns 44
        bridge.reprotectSockets()
        every { runtime.getSocketV4(0) } returns 55
        every { runtime.getSocketV6(0) } throws IOException("lost IPv6")
        bridge.reprotectSockets()
        assertEquals(listOf(31, 44, 55), protectedDescriptors)
        bridge.detachTun()
        verify(exactly = 1) { runtime.turnOff(0) }
    }

    @Test
    fun missingNativeFailureMessageUsesExceptionType() = runBlocking {
        every { runtime.turnOnAndGetSockets(any(), any(), any(), any()) } throws IOException()
        val failure = bridge.attachTun("wg", 34, ini, directory.path) { true }
        assertEquals("awgTurnOn failed: IOException", assertIs<WarpSdkBridge.AttachResult.Failed>(failure).reason)
        assertFalse(bridge.isRunning())
        verify(exactly = 1) { runtime.close() }
    }

    @Test
    fun fallbackRuntimeRetainsOnlyAvailableFamilyWhenOneLookupFails() {
        val failures = mutableSetOf(4)
        val fallback = object : AwgRuntime {
            override fun turnOn(name: String, tunFd: Int, ini: String, uapiPath: String) = 0
            override fun turnOff(handle: Int) = Unit
            override fun getSocketV4(handle: Int) = if (4 in failures) error("v4 unavailable") else 40
            override fun getSocketV6(handle: Int) = if (6 in failures) error("v6 unavailable") else 60
        }
        assertEquals(AwgTurnOnResult(0, -1, 60), fallback.turnOnAndGetSockets("wg", 32, ini, directory.path))
        failures.clear()
        failures += 6
        assertEquals(AwgTurnOnResult(0, 40, -1), fallback.turnOnAndGetSockets("wg", 32, ini, directory.path))
    }

    @Test
    fun proxyStartupPreservesUnrelatedFilesWhenSocketDirectoryHasNoStaleHandles() = runBlocking {
        val sockets = directory.resolve("sockets").also { it.mkdir() }
        val marker = sockets.resolve("session.info").apply { writeText("owned by client") }
        every { runtime.startProxy(any(), any(), any(), any(), any()) } returns 0
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        assertEquals("owned by client", marker.readText())
        bridge.stopProxy()
    }

    @Test
    fun malformedEndpointPortAndEmptyPublicKeyNeverExposeRawInput() {
        assertEquals(
            "PublicKey = ******\nEndpoint = ***\nEndpoint = ***",
            IniSanitizer.sanitize("PublicKey =   \nEndpoint = 192.0.2.1:12x\nEndpoint = 192.0.2.2:"),
        )
    }
}
