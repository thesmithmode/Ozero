package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class LinuxDesktopVpnRuntimeCancellationTest {
    @Test
    fun `cancel during engine startup closes engine and returns stopped`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = BlockingFailureEngine(entered, release)
        val runtime = LinuxDesktopVpnRuntime(engineFactory = { engine })

        try {
            val attempt = CompletableFuture.supplyAsync { runtime.connect("byedpi", "{}") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.cancelConnect())
            release.countDown()

            assertEquals(DesktopVpnController.State.STOPPED, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, runtime.state)
            assertNull(runtime.failure)
            assertTrue(runtime.startupCleanupComplete)
            assertTrue(engine.closed)
        } finally {
            release.countDown()
            runtime.close()
        }
    }

    private class BlockingFailureEngine(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "byedpi"

        @Volatile var closed = false
            private set

        override fun start(configJson: String): ProxyEngineSession {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw IllegalStateException("synthetic engine startup error")
        }

        override fun close() {
            closed = true
        }
    }
}
