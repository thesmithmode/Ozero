package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeHevTunnelGatewayLoggingTest : NativeHevTunnelGatewayFixture() {

    @Test
    fun `persistent logger receives load start stop movement idle and failure branches`(@TempDir tmp: File) {
        val logger = RecordingLogger()
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = logger
        try {
            val statsCalls = AtomicInteger(0)
            val observed = CountDownLatch(8)
            val gateway = NativeHevTunnelGateway(
                cacheDir = File(tmp, "cache"),
                loader = loader,
                nativeStart = { _, _ -> 0 },
                nativeStop = { error("stop failed") },
                nativeStats = {
                    observed.countDown()
                    when (statsCalls.incrementAndGet()) {
                        1 -> longArrayOf(0L, 0L, 0L, 0L)
                        2 -> longArrayOf(1L, 10L, 2L, 20L)
                        else -> longArrayOf(1L, 10L, 2L, 20L)
                    }
                },
                pollIntervalMs = 1L,
                statsPollerEnabled = true,
            )

            assertEquals(
                0,
                gateway.start(HevTunnelConfig(tunPfd = pfd(19), socksAddress = "127.0.0.1", socksPort = 1080)),
            )
            assertTrue(waitUntil { observed.count == 0L && logger.warns.any { it.contains("hev stats IDLE") } })
            gateway.stop()

            assertTrue(logger.infos.any { it.contains("checkpoint loadOnce returned") })
            assertTrue(logger.infos.any { it.contains("hev stats tx=") })
            assertTrue(logger.warns.any { it.contains("hev stats IDLE") })
            assertTrue(logger.warns.any { it.contains("TProxyStopService threw") })
        } finally {
            PersistentLoggers.instance = previous
        }
    }

    @Test
    fun `null persistent logger still starts and stops without logging branches`(@TempDir tmp: File) {
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = null
        try {
            var stopped = false
            val gateway = NativeHevTunnelGateway(
                cacheDir = tmp,
                loader = loader,
                nativeStart = { _, _ -> 0 },
                nativeStop = { stopped = true },
            )

            assertEquals(
                0,
                gateway.start(
                    HevTunnelConfig(
                        tunPfd = pfd(26),
                        socksAddress = "127.0.0.1",
                        socksPort = 1080,
                    ),
                ),
            )
            gateway.stop()

            assertTrue(stopped)
        } finally {
            PersistentLoggers.instance = previous
        }
    }

    @Test
    fun `null persistent logger loader failure skips native start without logging branches`(@TempDir tmp: File) {
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = null
        try {
            var nativeStarted = false
            val failingLoader = object : TProxyLoader {
                override fun loadOnce() = Unit
                override val libraryLoaded: Boolean = false
                override val loadError: String? = "missing"
            }
            val gateway = NativeHevTunnelGateway(
                cacheDir = tmp,
                loader = failingLoader,
                nativeStart = { _, _ ->
                    nativeStarted = true
                    0
                },
                nativeStop = {},
            )

            assertEquals(
                -1,
                gateway.start(
                    HevTunnelConfig(
                        tunPfd = pfd(27),
                        socksAddress = "127.0.0.1",
                        socksPort = 1080,
                    ),
                ),
            )
            assertFalse(nativeStarted)
        } finally {
            PersistentLoggers.instance = previous
        }
    }

    private class RecordingLogger : PersistentLogger {
        val infos = CopyOnWriteArrayList<String>()
        val warns = CopyOnWriteArrayList<String>()

        override fun trace(tag: String, msg: String) = Unit
        override fun debug(tag: String, msg: String) = Unit
        override fun info(tag: String, msg: String) {
            infos += msg
        }

        override fun warn(tag: String, msg: String, t: Throwable?) {
            warns += msg
        }

        override fun error(tag: String, msg: String, t: Throwable?) = Unit
    }
}
