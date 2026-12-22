package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyRuntimeController
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.windows.WindowsHevPrivilegedProvider
import ru.ozero.desktop.vpn.routing.RoutePlan

class SingboxDesktopConnectionPublicLifecycleMatrixTest {
    @Test
    fun `concurrent close waits for the same cleanup and rejects new starts`() {
        val stopping = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondCaller = CountDownLatch(1)
        val stops = AtomicInteger()
        val delegate = RecordingController()
        val controller = object : DesktopProxyRuntimeController by delegate {
            override fun stop(): DesktopVpnController.State {
                stops.incrementAndGet()
                stopping.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return delegate.stop()
            }
        }
        val connection = SingboxDesktopConnection(controller) { RecordingEngine() }
        val callers = Executors.newFixedThreadPool(2)
        try {
            val first = callers.submit<Boolean> { connection.stopAndClose() }
            assertTrue(stopping.await(5, TimeUnit.SECONDS))
            val second = callers.submit<Boolean> {
                secondCaller.countDown()
                connection.stopAndClose()
            }
            assertTrue(secondCaller.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { second.get(100, TimeUnit.MILLISECONDS) }
            assertEquals(
                ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome.Rejected,
                connection.connectWithOutcome(profile()).get(1, TimeUnit.SECONDS),
            )
            release.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertTrue(second.get(5, TimeUnit.SECONDS))
            assertEquals(1, stops.get())
        } finally {
            release.countDown()
            callers.shutdownNow()
            connection.stopAndClose()
        }
    }

    @Test
    fun `failed close can be retried before the connection is closed`() {
        val delegate = RecordingController()
        val stops = AtomicInteger()
        val controller = object : DesktopProxyRuntimeController by delegate {
            override fun stop(): DesktopVpnController.State =
                if (stops.incrementAndGet() == 1) DesktopVpnController.State.FAILED else delegate.stop()
        }
        val connection = SingboxDesktopConnection(controller) { RecordingEngine() }
        try {
            assertFalse(connection.stopAndClose())
            assertTrue(connection.stopAndClose())
            assertEquals(2, stops.get())
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `public connect verifies and disconnects an owned session`() {
        val engine = RecordingEngine()
        val controller = RecordingController()
        val connection = SingboxDesktopConnection(controller) { engine }

        try {
            connection.connect(profile())
            await {
                val snapshot = connection.snapshot()
                snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED && !snapshot.operationPending
            }
            val beforeVerify = connection.observedState.value.version
            assertTrue(connection.markVerified())
            assertEquals(DesktopVpnController.State.VERIFIED, connection.snapshot().state)
            assertEquals(beforeVerify + 1, connection.observedState.value.version)
            assertEquals(DesktopVpnController.State.VERIFIED, connection.observedState.value.snapshot.state)

            connection.disconnect()
            await { !connection.snapshot().operationPending }
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertEquals(DesktopVpnController.State.STOPPED, connection.observedState.value.snapshot.state)
            assertEquals(1, engine.sessionCloseCount)
            assertEquals(1, engine.engineCloseCount)
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `refresh publishes asynchronous controller failure exactly once`() {
        val engine = RecordingEngine()
        val controller = RecordingController()
        val connection = SingboxDesktopConnection(controller) { engine }

        try {
            connection.connect(profile())
            await {
                val snapshot = connection.snapshot()
                snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED && !snapshot.operationPending
            }
            controller.simulateExit()

            val failed = connection.refreshSnapshot()
            assertEquals(DesktopVpnController.State.FAILED, failed.state)
            assertNotNull(failed.errorMessage)
            val failedVersion = connection.observedState.value.version
            assertEquals(failed, connection.observedState.value.snapshot)

            assertEquals(failed, connection.refreshSnapshot())
            assertEquals(failedVersion, connection.observedState.value.version)
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `Windows host selection passes Windows provider and retries failed disconnect`() {
        val originalOsName = System.getProperty("os.name")
        val engine = RecordingEngine()
        val controller = RecordingController(stopFailures = 1)
        val connection = SingboxDesktopConnection(controller) { engine }
        try {
            System.setProperty("os.name", "Windows 11")
            connection.connect(profile())
            await {
                val snapshot = connection.snapshot()
                snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED && !snapshot.operationPending
            }
            assertTrue(controller.lastProvider is WindowsHevPrivilegedProvider)

            connection.disconnect()
            await { !connection.snapshot().operationPending }
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.snapshot().errorMessage.orEmpty().contains("системный туннель"))

            connection.disconnect()
            await {
                !connection.snapshot().operationPending &&
                    connection.snapshot().state == DesktopVpnController.State.STOPPED
            }
            assertEquals(1, engine.sessionCloseCount)
            assertEquals(1, engine.engineCloseCount)
        } finally {
            connection.stopAndClose()
            if (originalOsName ==
                null
            ) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
        }
    }

    private fun profile() = SingboxDesktopProfile.parse(
        """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],"outbounds":[{"type":"socks","server":"198.51.100.9","server_port":1080}]}""",
    )

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate()) {
            check(System.nanoTime() < deadline) { "Sing-box connection did not reach the expected lifecycle state" }
            Thread.sleep(5)
        }
    }

    private class RecordingEngine : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"
        var sessionCloseCount = 0
        var engineCloseCount = 0

        override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 1080) { sessionCloseCount++ }
        override fun close() {
            engineCloseCount++
        }
    }

    private class RecordingController(
        stopFailures: Int = 0,
    ) : DesktopProxyRuntimeController {
        override var currentState = DesktopVpnController.State.STOPPED
            private set
        private var stopFailuresRemaining = stopFailures
        private var session: ProxyEngineSession? = null
        var lastProvider: HevPrivilegedProvider? = null
            private set

        override fun markVerified(): Boolean {
            if (currentState != DesktopVpnController.State.ACTIVE_UNVERIFIED) return false
            currentState = DesktopVpnController.State.VERIFIED
            return true
        }

        override fun connect(
            engine: DesktopProxyEngine,
            configJson: String,
            tunnelConfig: HevSocksTunnelConfig,
            routePlan: RoutePlan,
            privilegedProvider: HevPrivilegedProvider,
        ): DesktopVpnController.State {
            lastProvider = privilegedProvider
            session = engine.start(configJson)
            return DesktopVpnController.State.ACTIVE_UNVERIFIED.also { currentState = it }
        }

        fun simulateExit() {
            currentState = DesktopVpnController.State.FAILED
        }

        override fun stop(): DesktopVpnController.State {
            if (stopFailuresRemaining > 0) {
                stopFailuresRemaining--
                return currentState
            }
            session?.close()
            session = null
            return DesktopVpnController.State.STOPPED.also { currentState = it }
        }
    }
}
