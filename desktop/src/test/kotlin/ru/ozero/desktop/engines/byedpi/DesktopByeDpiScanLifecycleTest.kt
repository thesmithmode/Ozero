package ru.ozero.desktop.engines.byedpi

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

internal class DesktopByeDpiScanLifecycleTest {
    private val address = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 5)) as Inet4Address
    private val candidate = DesktopByeDpiStrategyCandidate("-s1", "-s1")
    private val hosts = listOf("site.example")

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `held session is retained until probe finishes and unexpected exit cannot report success`(exit: Boolean) {
        val checkpoints = ArrayBlockingQueue<Int>(1)
        val resume = ArrayBlockingQueue<Int>(1)
        val processExit = CompletableFuture<Int>()
        val sessionClosed = AtomicInteger()
        val ownerClosed = AtomicInteger()
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = {
                val engine = object : DesktopProxyEngine {
                    override val id = "byedpi"
                    override fun start(configJson: String): ProxyEngineSession =
                        ProxyEngineSession("127.0.0.1", 24000, onExit = processExit) {
                            sessionClosed.incrementAndGet()
                        }
                }
                DesktopByeDpiScanRuntime(engine, AutoCloseable { ownerClosed.incrementAndGet() })
            },
            resolve = { address },
            idleNetwork = { true },
            cancelPendingNativeStart = {},
            probe = { host, _, _, _, _, _ ->
                repeat(3) { step ->
                    checkpoints.put(step)
                    check(resume.poll(5, TimeUnit.SECONDS) == step)
                }
                DesktopByeDpiSiteResult(host, 42, status = 200)
            },
        )
        val results = mutableListOf<DesktopByeDpiStrategyResult>()
        val task = FutureTask { scanner.run(listOf(candidate), hosts, 5, results::add) }
        val worker = Thread(task)
        worker.start()
        try {
            repeat(3) { step ->
                assertEquals(step, checkpoints.poll(5, TimeUnit.SECONDS))
                assertTrue(scanner.busy)
                assertEquals(0, sessionClosed.get())
                assertEquals(0, ownerClosed.get())
                assertTrue(results.isEmpty())
                if (exit && step == 2) processExit.complete(1)
                resume.put(step)
            }
            task.get(5, TimeUnit.SECONDS)
            assertEquals(1, sessionClosed.get())
            assertEquals(1, ownerClosed.get())
            assertFalse(scanner.busy)
            assertEquals(exit, results.single().startFailed)
            assertEquals(if (exit) 0 else 1, results.single().successfulSites)
        } finally {
            scanner.cancel()
            worker.join(5_000)
        }
    }

    @Test
    fun `cancelled scan stops owned session and same scanner can start again`() {
        val entered = CountDownLatch(1)
        val starts = AtomicInteger()
        val sessionClosed = AtomicInteger()
        val ownerClosed = AtomicInteger()
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = {
                val engine = object : DesktopProxyEngine {
                    override val id = "byedpi"
                    override fun start(configJson: String): ProxyEngineSession {
                        starts.incrementAndGet()
                        return ProxyEngineSession("127.0.0.1", 24000) { sessionClosed.incrementAndGet() }
                    }
                }
                DesktopByeDpiScanRuntime(engine, AutoCloseable { ownerClosed.incrementAndGet() })
            },
            resolve = { address },
            idleNetwork = { true },
            cancelPendingNativeStart = {},
            probe = { host, _, _, _, _, _ ->
                if (starts.get() == 1) {
                    entered.countDown()
                    CountDownLatch(1).await()
                }
                DesktopByeDpiSiteResult(host, 7, status = 200)
            },
        )
        val first = mutableListOf<DesktopByeDpiStrategyResult>()
        val worker = Thread { runCatching { scanner.run(listOf(candidate), hosts, 5, first::add) } }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(scanner.cancel())
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertFalse(scanner.busy)
            assertTrue(first.isEmpty())
            assertEquals(1, sessionClosed.get())
            assertEquals(1, ownerClosed.get())
            val second = mutableListOf<DesktopByeDpiStrategyResult>()
            scanner.run(listOf(candidate), hosts, 5, second::add)
            assertEquals(1, second.single().successfulSites)
            assertEquals(2, starts.get())
            assertEquals(2, sessionClosed.get())
            assertEquals(2, ownerClosed.get())
            assertFalse(scanner.busy)
        } finally {
            scanner.cancel()
            worker.join(5_000)
        }
    }
}
