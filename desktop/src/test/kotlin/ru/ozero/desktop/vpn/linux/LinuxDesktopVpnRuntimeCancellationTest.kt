package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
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
    fun `startup preserves an unrelated interrupt on the startup thread`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val process = RunningHevProcess()
        val controller = DesktopVpnController(
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {}
            },
            ::fakeHevRuntimeIdentity,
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
        try {
            var interruptAfterStartup = false
            val startupThread = Thread {
                runtime.connect("byedpi", "{}")
                interruptAfterStartup = Thread.currentThread().isInterrupted
            }
            runtime.afterControllerConnect = { Thread.currentThread().interrupt() }
            startupThread.start()
            startupThread.join(TimeUnit.SECONDS.toMillis(5))

            assertFalse(startupThread.isAlive)
            assertTrue(interruptAfterStartup)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `cancel is rejected while startup failure cleanup is running`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val cleanupInterrupted = CountDownLatch(1)
        val process = RunningHevProcess()
        val controller = DesktopVpnController(
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {
                    cleanupEntered.countDown()
                    while (releaseCleanup.count > 0) {
                        try {
                            releaseCleanup.await()
                        } catch (_: InterruptedException) {
                            cleanupInterrupted.countDown()
                        }
                    }
                }
            },
            ::fakeHevRuntimeIdentity,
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
            afterControllerConnect = { error("synthetic post-connect failure") }
        }
        val attempt = CompletableFuture.supplyAsync { runtime.connect("byedpi", "{}") }

        try {
            assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS))
            assertFalse(runtime.cancelConnect())
            assertEquals(1L, cleanupInterrupted.count)
            releaseCleanup.countDown()
            assertNotNull(runCatching { attempt.get(5, TimeUnit.SECONDS) }.exceptionOrNull())
            assertEquals(DesktopVpnController.State.FAILED, runtime.state)
            assertTrue(runtime.startupCleanupComplete)
        } finally {
            releaseCleanup.countDown()
            runtime.close()
        }
    }

    @Test
    fun `cancel clears its interrupt and preserves any preexisting interrupt`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assertFalse(cancelAfterPublication(preexistingInterrupt = false))
        assertTrue(cancelAfterPublication(preexistingInterrupt = true))
    }

    private fun cancelAfterPublication(preexistingInterrupt: Boolean): Boolean {
        val connected = CountDownLatch(1)
        val releasePublication = CountDownLatch(1)
        val process = RunningHevProcess()
        val controller = DesktopVpnController(
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {}
            },
            ::fakeHevRuntimeIdentity,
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
            val attempt = CompletableFuture.supplyAsync {
                if (preexistingInterrupt) Thread.currentThread().interrupt()
                val state = runtime.connect("byedpi", "{}")
                state to Thread.currentThread().isInterrupted
            }
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STARTING, runtime.state)
            assertTrue(runtime.cancelConnect())
            releasePublication.countDown()

            val (state, interruptedAfterConnect) = attempt.get(5, TimeUnit.SECONDS)
            assertEquals(DesktopVpnController.State.STOPPED, state)
            assertEquals(preexistingInterrupt, interruptedAfterConnect)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.state)
            assertTrue(runtime.startupCleanupComplete)
            assertTrue(process.closed)
            return interruptedAfterConnect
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

    private fun fakeHevRuntimeIdentity(): HevRuntimeIdentity = HevRuntimeIdentity(
        version = "2.20.0-ozero.1",
        platform = HevRuntimePlatform.LINUX_X86_64,
        executableSha256 = "0".repeat(64),
        wintunDllSha256 = null,
    )
}
