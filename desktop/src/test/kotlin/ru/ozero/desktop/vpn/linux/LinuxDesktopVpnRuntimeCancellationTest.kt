package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class LinuxDesktopVpnRuntimeCancellationTest {
    @Test
    fun `cancel during engine startup closes engine and returns stopped`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val engine = BlockingFailureEngine(entered, interrupted)
        val runtime = LinuxDesktopVpnRuntime(engineFactory = { engine })

        try {
            val attempt = CompletableFuture.supplyAsync { runtime.connect("byedpi", "{}") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.cancelConnect())
            assertTrue(interrupted.await(1, TimeUnit.SECONDS))

            assertEquals(DesktopVpnController.State.STOPPED, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, runtime.state)
            assertNull(runtime.failure)
            assertTrue(runtime.startupCleanupComplete)
            assertTrue(engine.closed)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `cancel while the startup factory runs closes the engine without connecting`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val factoryEntered = CountDownLatch(1)
        val factoryInterrupted = CountDownLatch(1)
        val startEntered = CountDownLatch(1)
        val engine = BlockingFailureEngine(startEntered, CountDownLatch(1))
        val runtime = LinuxDesktopVpnRuntime(
            engineFactory = {
                factoryEntered.countDown()
                try {
                    CountDownLatch(1).await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    factoryInterrupted.countDown()
                }
                engine
            },
        )

        try {
            val attempt = CompletableFuture.supplyAsync { runtime.connect("byedpi", "{}") }
            assertTrue(factoryEntered.await(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STARTING, runtime.state)
            assertTrue(runtime.cancelConnect())
            assertTrue(factoryInterrupted.await(5, TimeUnit.SECONDS))

            assertEquals(DesktopVpnController.State.STOPPED, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(1L, startEntered.count)
            assertNull(runtime.failure)
            assertTrue(runtime.startupCleanupComplete)
            assertTrue(engine.closed)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `cancel that interrupts the startup factory returns stopped`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val factoryEntered = CountDownLatch(1)
        val runtime = LinuxDesktopVpnRuntime(
            engineFactory = {
                factoryEntered.countDown()
                CountDownLatch(1).await(5, TimeUnit.SECONDS)
                error("Startup factory was not interrupted")
            },
        )

        try {
            val attempt = CompletableFuture.supplyAsync { runtime.connect("byedpi", "{}") }
            assertTrue(factoryEntered.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.cancelConnect())

            assertEquals(DesktopVpnController.State.STOPPED, attempt.get(5, TimeUnit.SECONDS))
            assertNull(runtime.failure)
            assertTrue(runtime.startupCleanupComplete)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `startup clears interrupt status before reusing its worker thread`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val process = RunningHevProcess()
        val controller = DesktopVpnController(
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {}
            },
        )
        val engine = object : DesktopProxyEngine {
            override val id = "byedpi"

            override fun start(configJson: String): ProxyEngineSession = ProxyEngineSession("127.0.0.1", 1080) {}
        }
        val runtime = LinuxDesktopVpnRuntime(
            controller = controller,
            privilegedProvider = HevPrivilegedProvider { process },
            engineFactory = { engine },
        ).apply {
            afterControllerConnect = { Thread.currentThread().interrupt() }
        }
        val worker = Executors.newSingleThreadExecutor()

        try {
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, worker.submit<DesktopVpnController.State> {
                runtime.connect("byedpi", "{}")
            }.get(5, TimeUnit.SECONDS))
            assertFalse(worker.submit<Boolean> { Thread.currentThread().isInterrupted }.get(5, TimeUnit.SECONDS))
        } finally {
            runtime.close()
            worker.shutdownNow()
        }
    }

    @Test
    fun `cancel after controller connects but before active publication stops the session`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val connected = CountDownLatch(1)
        val releasePublication = CountDownLatch(1)
        val process = RunningHevProcess()
        val controller = DesktopVpnController(
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {}
            },
        )
        val engine = object : DesktopProxyEngine {
            override val id = "byedpi"

            override fun start(configJson: String): ProxyEngineSession = ProxyEngineSession("127.0.0.1", 1080) {}
        }
        val runtime = LinuxDesktopVpnRuntime(
            controller = controller,
            privilegedProvider = HevPrivilegedProvider { process },
            engineFactory = { engine },
        ).apply {
            afterControllerConnect = {
                connected.countDown()
                var interrupted = false
                while (releasePublication.count > 0) {
                    try {
                        releasePublication.await()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
        }

        try {
            val attempt = CompletableFuture.supplyAsync { runtime.connect("byedpi", "{}") }
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STARTING, runtime.state)
            assertTrue(runtime.cancelConnect())
            releasePublication.countDown()

            assertEquals(DesktopVpnController.State.STOPPED, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, runtime.state)
            assertTrue(runtime.startupCleanupComplete)
            assertTrue(process.closed)
        } finally {
            releasePublication.countDown()
            runtime.close()
        }
    }

    private class BlockingFailureEngine(
        private val entered: CountDownLatch,
        private val interrupted: CountDownLatch,
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "byedpi"

        @Volatile var closed = false
            private set

        override fun start(configJson: String): ProxyEngineSession {
            entered.countDown()
            try {
                CountDownLatch(1).await(10, TimeUnit.SECONDS)
            } catch (failure: InterruptedException) {
                interrupted.countDown()
                throw failure
            }
            throw IllegalStateException("synthetic engine startup error")
        }

        override fun close() {
            closed = true
        }
    }

    private class RunningHevProcess : HevProcessHandle {
        private val exit = CompletableFuture<Int>()
        override val onExit = exit

        @Volatile var closed = false
            private set

        override fun isAlive(): Boolean = !exit.isDone
        override fun awaitExit(timeoutMillis: Long): Boolean = false
        override fun exitCodeOrNull(): Int? = null
        override fun close() {
            closed = true
            exit.complete(0)
        }
    }
}
