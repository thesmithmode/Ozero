package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeHevTunnelGatewayCoverageTest : NativeHevTunnelGatewayFixture() {

    @Test
    fun `start calls loader before nativeStart`(@TempDir tmp: File) {
        val events = mutableListOf<String>()
        val orderedLoader = object : TProxyLoader {
            override fun loadOnce() {
                events.add("load")
            }

            override val libraryLoaded: Boolean = true
            override val loadError: String? = null
        }
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = orderedLoader,
            nativeStart = { _, _ ->
                events.add("native")
                0
            },
            nativeStop = {},
        )

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(3), socksAddress = "127.0.0.1", socksPort = 1080))

        assertEquals(0, rc)
        assertEquals(listOf("load", "native"), events)
    }

    @Test
    fun `failed nativeStart does not mark gateway started`(@TempDir tmp: File) {
        var stopCalled = false
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> -3 },
            nativeStop = { stopCalled = true },
        )

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(4), socksAddress = "127.0.0.1", socksPort = 1080))
        gateway.stop()

        assertEquals(-3, rc)
        assertFalse(stopCalled)
    }

    @Test
    fun `loader failure returns minus one and skips nativeStart`(@TempDir tmp: File) {
        var nativeCalled = false
        val failingLoader = object : TProxyLoader {
            override fun loadOnce() = Unit
            override val libraryLoaded: Boolean = false
            override val loadError: String? = "missing"
        }
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = failingLoader,
            nativeStart = { _, _ ->
                nativeCalled = true
                0
            },
            nativeStop = {},
        )

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(10), socksAddress = "127.0.0.1", socksPort = 1080))

        assertEquals(-1, rc)
        assertFalse(nativeCalled)
    }

    @Test
    fun `default native callbacks support load failure before native calls`(@TempDir tmp: File) {
        val failingLoader = object : TProxyLoader {
            override fun loadOnce() = Unit
            override val libraryLoaded: Boolean = false
            override val loadError: String? = null
        }
        val gateway = NativeHevTunnelGateway(cacheDir = tmp, loader = failingLoader)

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(22), socksAddress = "127.0.0.1", socksPort = 1080))

        assertEquals(-1, rc)
    }

    @Test
    fun `default native start exception is converted to minus one`(@TempDir tmp: File) {
        val gateway = NativeHevTunnelGateway(cacheDir = tmp, loader = loader)

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(24), socksAddress = "127.0.0.1", socksPort = 1080))

        assertEquals(-1, rc)
    }

    @Test
    fun `nativeStart throw is converted to minus one and stop remains skipped`(@TempDir tmp: File) {
        var stopCalled = false
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> error("native boom") },
            nativeStop = { stopCalled = true },
        )

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(11), socksAddress = "127.0.0.1", socksPort = 1080))
        gateway.stop()

        assertEquals(-1, rc)
        assertFalse(stopCalled)
    }

    @Test
    fun `nativeStop throw is swallowed after successful start`(@TempDir tmp: File) {
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = { error("stop boom") },
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(12), socksAddress = "127.0.0.1", socksPort = 1080))
        gateway.stop()
        gateway.stop()

        assertTrue(true)
    }

    @Test
    fun `stop after successful start is idempotent`(@TempDir tmp: File) {
        val stopCalls = AtomicInteger(0)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = { stopCalls.incrementAndGet() },
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(6), socksAddress = "127.0.0.1", socksPort = 1080))
        gateway.stop()
        gateway.stop()

        assertEquals(1, stopCalls.get())
    }
}
