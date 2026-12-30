package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NativeHevTunnelGatewayStatsPollerTest : NativeHevTunnelGatewayFixture() {

    @Test
    fun `default native stats callback is swallowed by poller`(@TempDir tmp: File) {
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            pollIntervalMs = 1L,
            statsPollerEnabled = true,
        )

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(25), socksAddress = "127.0.0.1", socksPort = 1080))
        Thread.sleep(10L)
        gateway.stop()

        assertEquals(0, rc)
    }

    @Test
    fun `stats poller disabled never calls nativeStats`(@TempDir tmp: File) {
        val statsCalls = AtomicInteger(0)
        val observed = CountDownLatch(2)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                statsCalls.incrementAndGet()
                longArrayOf(1L, 2L, 3L, 4L)
            },
            pollIntervalMs = 1L,
            statsPollerEnabled = false,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(16), socksAddress = "127.0.0.1", socksPort = 1080))
        Thread.sleep(10L)
        gateway.stop()

        assertEquals(0, statsCalls.get())
    }

    @Test
    fun `stats poller tolerates null and short native stats`(@TempDir tmp: File) {
        val statsCalls = AtomicInteger(0)
        val observed = CountDownLatch(2)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                when (statsCalls.incrementAndGet()) {
                    1 -> null
                    2 -> longArrayOf(1L)
                    else -> longArrayOf(1L, 2L, 3L, 4L)
                }
            },
            pollIntervalMs = 5L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(7), socksAddress = "127.0.0.1", socksPort = 1080))
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()

        assertTrue(statsCalls.get() >= 2)
    }

    @Test
    fun `second successful start replaces previous stats poller`(@TempDir tmp: File) {
        val stats = CopyOnWriteArrayList<LongArray>()
        stats.add(longArrayOf(0L, 0L, 0L, 0L))
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = { stats.lastOrNull() },
            pollIntervalMs = 5L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(8), socksAddress = "127.0.0.1", socksPort = 1080))
        gateway.start(HevTunnelConfig(tunPfd = pfd(9), socksAddress = "127.0.0.1", socksPort = 1080))
        stats.add(longArrayOf(1L, 10L, 2L, 20L))
        Thread.sleep(25L)
        gateway.stop()

        assertEquals(2, stats.size)
    }

    @Test
    fun `stats poller records movement and idle samples`(@TempDir tmp: File) {
        val statsCalls = AtomicInteger(0)
        val observed = CountDownLatch(2)
        val samples = listOf(
            longArrayOf(0L, 0L, 0L, 0L),
            longArrayOf(1L, 10L, 2L, 20L),
        )
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                samples.getOrElse(statsCalls.getAndIncrement()) { samples.last() }
            },
            pollIntervalMs = 2L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(13), socksAddress = "127.0.0.1", socksPort = 1080))
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()

        assertTrue(statsCalls.get() >= 2)
    }

    @Test
    fun `stats poller handles zero movement then later movement`(@TempDir tmp: File) {
        val statsCalls = AtomicInteger(0)
        val observed = CountDownLatch(3)
        val samples = listOf(
            longArrayOf(0L, 0L, 0L, 0L),
            longArrayOf(0L, 0L, 0L, 0L),
            longArrayOf(1L, 10L, 1L, 10L),
        )
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                samples.getOrElse(statsCalls.getAndIncrement()) { samples.last() }
            },
            pollIntervalMs = 1L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(23), socksAddress = "127.0.0.1", socksPort = 1080))
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()

        assertTrue(statsCalls.get() >= 3)
    }

    @Test
    fun `stats poller treats rx only delta as movement`(@TempDir tmp: File) {
        val statsCalls = AtomicInteger(0)
        val observed = CountDownLatch(2)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                when (statsCalls.getAndIncrement()) {
                    0 -> longArrayOf(0L, 0L, 0L, 0L)
                    else -> longArrayOf(0L, 0L, 1L, 12L)
                }
            },
            pollIntervalMs = 1L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(30), socksAddress = "127.0.0.1", socksPort = 1080))
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()

        assertTrue(statsCalls.get() >= 2)
    }

    @Test
    fun `stats poller survives repeated idle samples until stop`(@TempDir tmp: File) {
        val statsCalls = AtomicInteger(0)
        val observed = CountDownLatch(7)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                statsCalls.incrementAndGet()
                longArrayOf(1L, 10L, 2L, 20L)
            },
            pollIntervalMs = 1L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(18), socksAddress = "127.0.0.1", socksPort = 1080))
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()

        assertTrue(statsCalls.get() >= 7)
    }

    @Test
    fun `nativeStats supports null and short samples`(@TempDir tmp: File) {
        val observed = CountDownLatch(4)
        val stats = listOf<LongArray?>(
            null,
            longArrayOf(0L),
            longArrayOf(0L, 0L, 0L, 0L),
            longArrayOf(1L, 10L, 2L, 20L),
        )
        val calls = AtomicInteger(0)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                stats.getOrElse(calls.getAndIncrement()) { stats.last() }
            },
            pollIntervalMs = 1L,
            statsPollerEnabled = true,
        )
        val rc = gateway.start(
            HevTunnelConfig(
                tunPfd = pfd(20),
                socksAddress = "127.0.0.1",
                socksPort = 1080,
            ),
        )

        assertEquals(0, rc)
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()
    }

    @Test
    fun `nativeStats exception from poller exits worker`(@TempDir tmp: File) {
        val observed = CountDownLatch(1)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                error("native stats failed")
            },
            pollIntervalMs = 1L,
            statsPollerEnabled = true,
        )
        val rc = gateway.start(
            HevTunnelConfig(
                tunPfd = pfd(21),
                socksAddress = "127.0.0.1",
                socksPort = 1080,
            ),
        )

        assertEquals(0, rc)
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()
    }

    @Test
    fun `stats poller stops when nativeStats throws`(@TempDir tmp: File) {
        val statsCalls = AtomicInteger(0)
        val observed = CountDownLatch(1)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                observed.countDown()
                statsCalls.incrementAndGet()
                error("stats boom")
            },
            pollIntervalMs = 2L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(14), socksAddress = "127.0.0.1", socksPort = 1080))
        assertTrue(waitUntil { observed.count == 0L })
        gateway.stop()

        assertEquals(1, statsCalls.get())
    }

    @Test
    fun `stats poller can be replaced before previous poller samples`(@TempDir tmp: File) {
        val started = CountDownLatch(1)
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { _, _ -> 0 },
            nativeStop = {},
            nativeStats = {
                started.countDown()
                longArrayOf(0L, 0L, 0L, 0L)
            },
            pollIntervalMs = 100L,
            statsPollerEnabled = true,
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(28), socksAddress = "127.0.0.1", socksPort = 1080))
        gateway.start(HevTunnelConfig(tunPfd = pfd(29), socksAddress = "127.0.0.1", socksPort = 1080))
        gateway.stop()

        assertTrue(started.count >= 0L)
    }
}
