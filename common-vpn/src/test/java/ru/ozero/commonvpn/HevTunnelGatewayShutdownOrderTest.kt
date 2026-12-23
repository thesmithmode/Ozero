package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HevTunnelGatewayShutdownOrderTest {

    private val loader = object : TProxyLoader {
        override fun loadOnce() = Unit
        override val libraryLoaded: Boolean = true
        override val loadError: String? = null
    }

    private fun pfd(fd: Int): ParcelFileDescriptor = mockk(relaxed = true) {
        every { this@mockk.fd } returns fd
    }

    @Test
    fun `stop вызывает только nativeStop — gateway не владеет fd`(@TempDir tmp: File) {
        val events = mutableListOf<String>()
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = { events.add("nativeStop") },
        )
        gateway.start(HevTunnelConfig(tunPfd = pfd(42), socksAddress = "127.0.0.1", socksPort = 1080))

        gateway.stop()

        assertEquals(
            listOf("nativeStop"),
            events,
            "Gateway больше НЕ закрывает fd. Закрытие — ответственность OzeroVpnService.tunFdRef в " +
                "performShutdown ПОСЛЕ nativeStop. Это симметрия с upstream ByeDPIAndroid/ByeByeDPI: " +
                "raw fd передаётся в native, OzeroVpnService.tunFdRef.close() в shutdown finally.",
        )
    }

    @Test
    fun `stop без предшествующего start не вызывает nativeStop`(@TempDir tmp: File) {
        var stopCalled = 0
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = { stopCalled++ },
        )

        gateway.stop()

        assertEquals(
            0,
            stopCalled,
            "TProxyStopService без предшествующего TProxyStartService блокирует libhev mutex " +
                "(следующий start висит). Sentinel против регрессии: chain failed at step 0 → " +
                "performShutdown.tunnelGateway.stop() → next BYEDPI start hung forever.",
        )
    }

    @Test
    fun `stop после failed start не вызывает nativeStop`(@TempDir tmp: File) {
        var stopCalled = 0
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> -1 },
            nativeStop = { stopCalled++ },
        )
        gateway.start(HevTunnelConfig(tunPfd = pfd(1), socksAddress = "127.0.0.1", socksPort = 1080))

        gateway.stop()

        assertEquals(0, stopCalled, "Failed start (code != 0) не помечает gateway как started")
    }

    @Test
    fun `stop before native success retires late owner without publishing it`(@TempDir tmp: File) {
        var starts = 0
        var stops = 0
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var gateway: NativeHevTunnelGateway
        gateway = NativeHevTunnelGateway(
            cacheDir = tmp, loader = loader,
            nativeStart = { _, _ ->
                if (++starts == 1) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    // STOP arrives after entry into JNI but before its successful return.
                    gateway.stop()
                }
                0
            },
            nativeStop = { stops++ },
        )
        val executor = Executors.newSingleThreadExecutor()
        val first = HevTunnelConfig(tunPfd = pfd(33), socksAddress = "127.0.0.1", socksPort = 1080)
        val next = HevTunnelConfig(tunPfd = pfd(34), socksAddress = "127.0.0.1", socksPort = 1081)
        try {
            val late = executor.submit<Int> { gateway.start(first) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(-1, gateway.start(next))
            release.countDown()
            assertEquals(-1, late.get(5, TimeUnit.SECONDS))
            assertEquals(1, stops)
            gateway.stop()
            assertEquals(1, stops)
            assertEquals(0, gateway.start(next))
            assertEquals(2, starts)
            gateway.stop()
            assertEquals(2, stops)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `stop during library setup never passes a retired descriptor to JNI`(@TempDir tmp: File) {
        var nativeStarts = 0
        var nativeStops = 0
        lateinit var gateway: NativeHevTunnelGateway
        gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = object : TProxyLoader {
                override fun loadOnce() = gateway.stop()
                override val libraryLoaded = true
                override val loadError: String? = null
            },
            nativeStart = { _, _ -> ++nativeStarts },
            nativeStop = { nativeStops++ },
        )
        val config = HevTunnelConfig(tunPfd = pfd(7), socksAddress = "127.0.0.1", socksPort = 1080)
        assertEquals(-1, gateway.start(config))
        assertEquals(0, nativeStarts)
        assertEquals(0, nativeStops)
    }

    @Test
    fun `a failed native teardown cannot start a second runner and remains retryable`(@TempDir tmp: File) {
        var starts = 0
        var stops = 0
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp, loader = loader,
            nativeStart = { _, _ ->
                starts++
                0
            },
            nativeStop = { if (++stops == 1) error("fixture: stop failed") },
            statsPollerEnabled = false,
        )
        val config = HevTunnelConfig(tunPfd = pfd(7), socksAddress = "127.0.0.1", socksPort = 1080)
        assertEquals(0, gateway.start(config))
        assertEquals(-1, gateway.start(config))
        assertEquals(1, starts)
        gateway.stop()
        assertEquals(2, stops)
        assertEquals(0, gateway.start(config))
        gateway.stop()
        assertEquals(2, starts)
        assertEquals(3, stops)
    }

    @Test
    fun `stop после успешного start вызывает nativeStop ровно один раз`(@TempDir tmp: File) {
        var nativeStops = 0
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = { nativeStops++ },
        )
        gateway.start(HevTunnelConfig(tunPfd = pfd(1), socksAddress = "127.0.0.1", socksPort = 1080))

        gateway.stop()
        gateway.stop()

        assertEquals(1, nativeStops, "stop идемпотентен — повторный вызов skip'ается через started flag")
    }
}
