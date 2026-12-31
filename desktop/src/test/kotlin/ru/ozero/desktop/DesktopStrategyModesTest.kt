package ru.ozero.desktop

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.strategy.EvolutionUiPhase
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiScanRuntime
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiSiteResult
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

internal class DesktopStrategyModesTest : MainDesktopActionFixture() {
    override val capabilities = ByeDpiDesktopCapabilities(true, true, true, "test")
    private val sessions = AtomicInteger()
    private val starts = AtomicInteger()
    private var failStop = false
    private val deep = StrategyTestSettings(evolutionPopulationSize = 25, evolutionMaxGenerations = 2)
    private val engine = object : DesktopProxyEngine {
        override val id = "byedpi"
        override fun start(configJson: String): ProxyEngineSession {
            starts.incrementAndGet()
            sessions.incrementAndGet()
            return ProxyEngineSession("127.0.0.1", 24000) {
                sessions.decrementAndGet()
                check(!failStop)
            }
        }
    }

    @Test
    fun `fast uses only custom commands and retries failed requests up to the configured count`() {
        val attempts = mutableMapOf<String, Int>()
        val settings = StrategyTestSettings(
            evolutionMode = false, useCustomStrategies = true, customStrategies = "-s1",
            requestsPerDomain = 3, concurrentLimit = 1, timeoutSeconds = 15,
        )
        start(settings) { host, timeout ->
            assertEquals(15000, timeout)
            val attempt = attempts.merge(host, 1, Int::plus)
            DesktopByeDpiSiteResult(host, 5, if (attempt == 1) 503 else 204)
        }
        finish()
        val result = desktop.byeDpiStrategyState.results.single()
        assertEquals("-s1", result.candidate.arguments)
        assertTrue(result.successfulSites > 0)
        assertEquals(result.sites.associate { it.host to 2 }, attempts)
        assertNull(desktop.byeDpiStrategyState.evolution)
    }

    @Test
    fun `deep publishes measured winners and applies the exact selected command after cleanup`() {
        start(deep) { host, _ -> DesktopByeDpiSiteResult(host, 5, 204) }
        finish()
        val state = desktop.byeDpiStrategyState
        val progress = assertEvaluationStopped()
        assertEquals(EvolutionUiPhase.Finished, progress.phase)
        assertTrue(progress.generation in 1..2)
        val command = progress.topChromosomes.first().first
        val winner = state.results.single { it.candidate.arguments == command }
        assertTrue(winner.successfulSites > 0)
        SwingUtilities.invokeAndWait { desktop.applyByeDpiStrategyResult(winner) }
        assertEquals(command, desktop.byeDpiSettings.args)
        assertFalse(desktop.byeDpiSettings.useUiMode)
    }

    @Test
    fun `stop during deep evaluation closes its listener and never records a completed generation`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        start(deep) { host, _ ->
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            DesktopByeDpiSiteResult(host, 5, 204)
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            awaitUi { byeDpiStrategyState.evolution?.evaluatingCommand != null }
            SwingUtilities.invokeAndWait { desktop.stopByeDpiStrategyProbe() }
            finish()
            assertNull(desktop.byeDpiStrategyState.completedAtMillis)
            assertFalse(assertEvaluationStopped().phase == EvolutionUiPhase.Finished)
            assertNull(desktop.byeDpiStrategyHistoryStore.load())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a failed listener close aborts deep search before starting another candidate`() {
        failStop = true
        start(deep) { host, _ -> DesktopByeDpiSiteResult(host, 5, 204) }
        awaitUi { !byeDpiStrategyBlocksConnection && byeDpiStrategyReservation == null }
        assertEquals(1, starts.get())
        assertEquals(0, sessions.get())
        assertNotNull(desktop.byeDpiStrategyState.error)
        assertNull(desktop.byeDpiStrategyState.completedAtMillis)
        assertFalse(assertEvaluationStopped().phase == EvolutionUiPhase.Finished)
    }

    @Test
    fun `failed preflight ends initialization without completing deep search`() {
        start(deep, idleNetwork = { false }) { _, _ -> error("Unexpected probe") }
        awaitUi { !byeDpiStrategyBlocksConnection && byeDpiStrategyReservation == null }
        assertEquals(0, starts.get())
        assertNotNull(desktop.byeDpiStrategyState.error)
        assertNull(desktop.byeDpiStrategyState.completedAtMillis)
        assertFalse(assertEvaluationStopped().phase == EvolutionUiPhase.Finished)
    }

    private fun assertEvaluationStopped() = checkNotNull(desktop.byeDpiStrategyState.evolution).also {
        assertNull(it.evaluatingCommand)
        assertFalse(it.isInitializing)
    }

    private fun start(
        settings: StrategyTestSettings,
        idleNetwork: () -> Boolean = { true },
        measure: (String, Int) -> DesktopByeDpiSiteResult,
    ) {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(engine, AutoCloseable { check(sessions.get() == 0) }) },
            resolve = { InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)) as Inet4Address },
            idleNetwork = idleNetwork, cancelPendingNativeStart = {},
            probe = { host, _, _, timeout, _, _ -> measure(host, timeout) },
        )
        with(desktop) {
            SwingUtilities.invokeAndWait {
                ui = DesktopAppUiOverrides(byeDpiStrategyScan = scanner)
                byeDpiStrategyOptions.update(settings)
                startByeDpiStrategyProbe("telegram_lite")
                assertTrue(byeDpiStrategyBlocksConnection)
            }
        }
    }

    private fun finish() {
        awaitUi { !byeDpiStrategyBlocksConnection && byeDpiStrategyReservation == null }
        assertEquals(0, sessions.get())
        assertNull(desktop.byeDpiStrategyState.error)
    }
}
