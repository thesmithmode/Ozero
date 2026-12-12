package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.IOException
import java.util.stream.Stream

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class WindowsAmneziaWarpSessionProviderBehaviorMatrixTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @ParameterizedTest(name = "invalid tunnel identity is rejected before OS access: {0}")
    @MethodSource("invalidTunnelNames")
    fun `install and recovery reject malformed tunnel identities`(name: String) = withPlatform("Windows 11") {
        repeat(2) {
            assertThrows(IllegalArgumentException::class.java) {
                provider.installServiceTunnel("[Interface]\n[Peer]", name)
            }
            assertThrows(IllegalArgumentException::class.java) { provider.recoverServiceTunnel(name) }
        }
    }

    @ParameterizedTest(name = "invalid config is rejected during preflight: {0}")
    @MethodSource("invalidConfigs")
    fun `install rejects blank and oversized configs without touching runtime`(config: String) =
        withPlatform("Windows 11") {
            repeat(2) {
                assertThrows(IllegalArgumentException::class.java) {
                    provider.installServiceTunnel(config, "ozero123456789")
                }
            }
        }

    @Test
    fun `process exit cancellation short circuits remaining handles on each repeated cleanup attempt`() {
        repeat(2) {
            var laterHandleCalls = 0
            val handles = listOf(
                WindowsAmneziaWarpProcessExitHandle { false },
                WindowsAmneziaWarpProcessExitHandle {
                    laterHandleCalls++
                    true
                },
            )

            assertEquals(false, WindowsAmneziaWarpProcessWait.awaitAll(handles, timeoutMillis = 100))
            assertEquals(0, laterHandleCalls)
        }
    }

    @Test
    fun `cleanup interruption preserves interrupt status and reports an IO failure`() {
        try {
            val interrupted = assertThrows(IOException::class.java) {
                WindowsWarpRuntimeFileDeletion.delete(
                    assertTunnelUnregistered = {},
                    inspect = { WindowsWarpRuntimeDeleteTarget(WindowsWarpRuntimeFileRole.EXECUTABLE, false, false) },
                    delete = {
                        Thread.currentThread().interrupt()
                        WindowsWarpRuntimeDeleteResult(false, WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION)
                    },
                    retryStartedAtNanos = 0,
                    nowNanos = { 0 },
                )
            }
            assertEquals(InterruptedException::class.java, interrupted.cause?.javaClass)
            assertEquals("WARP runtime cleanup retry was interrupted.", interrupted.message)
            assertEquals(true, Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    private fun withPlatform(osName: String, block: () -> Unit) {
        val original = System.getProperty("os.name")
        try {
            System.setProperty("os.name", osName)
            block()
        } finally {
            if (original == null) System.clearProperty("os.name") else System.setProperty("os.name", original)
        }
    }

    companion object {
        @JvmStatic
        fun invalidTunnelNames(): Stream<String> = Stream.of(
            "",
            "ozero12345678",
            "ozero12345678_",
            "ozero1234567890",
            "ozero123456789/../other",
        )

        @JvmStatic
        fun invalidConfigs(): Stream<String> = Stream.of("", " \n\t", "x".repeat(65_537))
    }
}
