package ru.ozero.desktop

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiProbeFailure
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiScanRuntime
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiSiteResult
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCandidate
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

internal class MainByeDpiStrategyActionsTest : MainDesktopActionFixture() {
    override val capabilities = ByeDpiDesktopCapabilities(true, true, true, "test")

    @Test
    fun `scan shares exact idle reservation with every connect path and releases only after native close`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val entered = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val starts = AtomicInteger()
        val engine = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String): ProxyEngineSession {
                starts.incrementAndGet()
                return ProxyEngineSession("127.0.0.1", 24000) {}
            }
        }
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = {
                DesktopByeDpiScanRuntime(
                    engine,
                    AutoCloseable {
                        closing.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                )
            },
            resolve = { InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)) as Inet4Address },
            idleNetwork = { true },
            cancelPendingNativeStart = {},
            probe = { _, _, _, _, _, _ ->
                entered.countDown()
                CountDownLatch(1).await()
                error("Scan cancellation did not interrupt the probe")
            },
        )
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(byeDpiStrategyScan = scanner)
                    byeDpiStrategyOptions.update(StrategyTestSettings(evolutionMode = false, delayBetweenMs = 0))
                    val connection = checkNotNull(engineSwitch.registerCancellation("warp"))
                    startByeDpiStrategyProbe("general")
                    assertFalse(byeDpiStrategyState.running)
                    engineSwitch.releaseCancellation(connection)
                    startByeDpiStrategyProbe("general")
                    assertTrue(byeDpiStrategyState.running)
                    assertNull(engineSwitch.registerCancellation("warp"))
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait { stopByeDpiStrategyProbe() }
                assertTrue(closing.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    assertTrue(desktopProbeBlocksConnection)
                    assertNull(engineSwitch.registerCancellation("fptn"))
                }
                release.countDown()
                awaitUi { !byeDpiStrategyBlocksConnection && byeDpiStrategyReservation == null }
                SwingUtilities.invokeAndWait {
                    checkNotNull(engineSwitch.reserveIdleProbe()).close()
                    assertEquals(1, starts.get())
                    assertNull(byeDpiStrategyHistoryStore.load())
                }
                runBlocking {
                    withContext(Dispatchers.Main) {
                        loadByeDpiStrategyHistory(explicit = true)
                        assertEquals(
                            DesktopByeDpiStrategyState.HistoryWarning.NO_SAVED_SCAN,
                            byeDpiStrategyState.historyWarning,
                        )
                    }
                }
            }
        } finally {
            release.countDown()
            scanner.cancel()
            scanner.stopAndClose()
        }
    }

    @Test
    fun `cancelled scan releases reservation and a later scan can finish and save`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val entered = CountDownLatch(1)
        val starts = AtomicInteger()
        val closed = AtomicInteger()
        val engine = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String): ProxyEngineSession {
                starts.incrementAndGet()
                return ProxyEngineSession("127.0.0.1", 24000) {}
            }
        }
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(engine, AutoCloseable { closed.incrementAndGet() }) },
            resolve = { InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 5)) as Inet4Address },
            idleNetwork = { true },
            cancelPendingNativeStart = {},
            probe = { host, _, _, _, _, _ ->
                if (closed.get() == 0) {
                    entered.countDown()
                    CountDownLatch(1).await()
                }
                DesktopByeDpiSiteResult(host, 5, 204)
            },
        )
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(byeDpiStrategyScan = scanner)
                    byeDpiStrategyOptions.update(StrategyTestSettings(evolutionMode = false, delayBetweenMs = 0))
                    startByeDpiStrategyProbe("telegram_lite")
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait { stopByeDpiStrategyProbe() }
                awaitUi { !byeDpiStrategyBlocksConnection && byeDpiStrategyReservation == null }
                assertEquals(1, closed.get())
                assertNull(byeDpiStrategyHistoryStore.load())
                SwingUtilities.invokeAndWait { startByeDpiStrategyProbe("telegram_lite") }
                awaitUi { !byeDpiStrategyBlocksConnection && byeDpiStrategyReservation == null }
                val saved = checkNotNull(byeDpiStrategyHistoryStore.load())
                assertEquals("telegram_lite", saved.groupId)
                assertEquals(DesktopByeDpiStrategyCatalog.candidates().size, saved.results.size)
                assertTrue(saved.results.any { it.successfulSites > 0 })
                assertTrue(starts.get() > 1)
                assertEquals(2, closed.get())
            }
        } finally {
            scanner.cancel()
            scanner.stopAndClose()
        }
    }

    @Test
    fun `complete scan is saved only after cleanup and restores results without changing engine settings`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val closed = AtomicInteger()
        val engine = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String): ProxyEngineSession = ProxyEngineSession("127.0.0.1", 24000) {}
        }
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(engine, AutoCloseable { closed.incrementAndGet() }) },
            resolve = { InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)) as Inet4Address },
            idleNetwork = { true },
            cancelPendingNativeStart = {},
            probe = { host, _, _, _, _, _ -> DesktopByeDpiSiteResult(host, 5, 204) },
        )
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(byeDpiStrategyScan = scanner)
                    byeDpiStrategyOptions.update(StrategyTestSettings(evolutionMode = false, delayBetweenMs = 0))
                    startByeDpiStrategyProbe("telegram_lite")
                    assertTrue(byeDpiStrategyState.running)
                }
                awaitUi { !byeDpiStrategyBlocksConnection && byeDpiStrategyReservation == null }
                val previous = checkNotNull(byeDpiStrategyHistoryStore.load())
                assertEquals(1, closed.get())
                assertEquals("telegram_lite", previous.groupId)
                assertEquals(DesktopByeDpiStrategyCatalog.candidates().size, previous.results.size)
                assertTrue(previous.results.any { it.successfulSites > 0 })
                val settingsBefore = byeDpiSettingsStore.load()
                runBlocking {
                    withContext(Dispatchers.Main) {
                        // Model reopening the app: load from the durable file,
                        // not the scan job, without automatically applying a winner.
                        byeDpiStrategyState = DesktopByeDpiStrategyState()
                        byeDpiStrategyHistoryChecked = false
                        loadByeDpiStrategyHistory()
                        assertEquals(previous.results, byeDpiStrategyState.results)
                        assertEquals(previous.completedAtMillis, byeDpiStrategyState.completedAtMillis)
                        assertEquals(previous.groupId, byeDpiStrategyState.groupId)
                        assertFalse(byeDpiStrategyState.running)
                        assertEquals(settingsBefore, byeDpiSettingsStore.load())
                        byeDpiStrategyState = DesktopByeDpiStrategyState(running = true, groupId = "general")
                        byeDpiStrategyHistoryChecked = false
                        loadByeDpiStrategyHistory()
                        assertTrue(byeDpiStrategyState.running)
                        assertEquals("general", byeDpiStrategyState.groupId)
                        assertTrue(byeDpiStrategyState.results.isEmpty())
                        loadByeDpiStrategyHistory(explicit = true)
                        assertTrue(byeDpiStrategyState.running)
                        byeDpiStrategyState = byeDpiStrategyState.copy(running = false)
                        loadByeDpiStrategyHistory(explicit = true)
                        assertEquals(previous.results, byeDpiStrategyState.results)
                        assertEquals(previous.groupId, byeDpiStrategyState.groupId)
                        assertEquals(settingsBefore, byeDpiSettingsStore.load())
                    }
                }
            }
        } finally {
            scanner.stopAndClose()
        }
    }

    @Test
    fun `apply measured strategy preserves exact own hosts filter and refuses unknown or unsuccessful candidates`() {
        val current = DesktopByeDpiSettings(
            args = "-s1",
            hostsMode = DesktopByeDpiHostsMode.WHITELIST,
            hosts = listOf("allowed.example"),
            useUiMode = true,
        )
        val good = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-d1", "-d1"),
            listOf(DesktopByeDpiSiteResult("site.example", 42, status = 206)),
        )
        val failed = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s2", "-s2"),
            listOf(DesktopByeDpiSiteResult("site.example", 1000, failure = DesktopByeDpiProbeFailure.TIMEOUT)),
        )
        with(desktop) {
            SwingUtilities.invokeAndWait {
                byeDpiSettingsStore.save(current)
                byeDpiSettings = current
                byeDpiStrategyState = DesktopByeDpiStrategyState(results = listOf(good, failed))
                applyByeDpiStrategyResult(failed)
                applyByeDpiStrategyResult(good.copy(candidate = DesktopByeDpiStrategyCandidate("-s2", "-s2")))
                assertEquals(current, byeDpiSettingsStore.load())
                applyByeDpiStrategyResult(good)
                val expected = current.copy(args = "-d1", useUiMode = false)
                assertEquals(expected, byeDpiSettings)
                assertEquals(expected, byeDpiSettingsStore.load())
            }
        }
    }

    @Test
    fun `saved strategy actions are explicit, preserve active configuration and refuse a pending probe`() {
        val initial = DesktopByeDpiSettings(
            args = "-s1", hostsMode = DesktopByeDpiHostsMode.WHITELIST, hosts = listOf("allowed.example"),
            useUiMode = true,
        )
        with(desktop) {
            SwingUtilities.invokeAndWait {
                byeDpiSettingsStore.save(initial)
                byeDpiSettings = initial
                assertTrue(editByeDpiSavedStrategy(null, "Candidate", "-s2"))
                val saved = byeDpiSettingsStore.load().savedStrategies.single()
                assertEquals(initial.args, byeDpiSettings.args)
                assertTrue(pinByeDpiSavedStrategy(saved.id, true))
                assertTrue(editByeDpiSavedStrategy(saved.id, "Renamed", "-s3"))
                assertEquals(initial.args, byeDpiSettingsStore.load().args)
                byeDpiStrategyState = DesktopByeDpiStrategyState(running = true)
                assertFalse(applyByeDpiSavedStrategy(saved.id))
                assertFalse(deleteByeDpiSavedStrategy(saved.id))
                assertFalse(editByeDpiSavedStrategy(null, "Blocked", "-s4"))
                byeDpiStrategyState = DesktopByeDpiStrategyState()
                assertTrue(applyByeDpiSavedStrategy(saved.id))
                val applied = byeDpiSettingsStore.load()
                assertEquals("-s3", applied.args)
                assertFalse(applied.useUiMode)
                assertEquals("-s3", applied.effectiveArgs())
                assertEquals(initial.hosts, applied.hosts)
                assertEquals(initial.hostsMode, applied.hostsMode)
                assertTrue(applied.savedStrategies.single().pinned)
                assertTrue(deleteByeDpiSavedStrategy(saved.id))
                assertEquals(applied.copy(savedStrategies = emptyList()), byeDpiSettingsStore.load())
            }
        }
    }
}
