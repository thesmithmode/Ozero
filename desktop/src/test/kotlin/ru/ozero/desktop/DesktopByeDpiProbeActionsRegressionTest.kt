package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiScanRuntime
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

internal class DesktopByeDpiProbeActionsRegressionTest : MainDesktopActionFixture() {
    override val capabilities = ByeDpiDesktopCapabilities(true, true, true, "test")

    @Test
    fun `failed scan cleanup retains the exact UI reservation until explicit Stop succeeds`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val allocations = AtomicInteger()
        val stops = AtomicInteger()
        val allowStop = AtomicBoolean(false)
        val engine = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String): ProxyEngineSession = throw IOException("native start refused")
        }
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = {
                allocations.incrementAndGet()
                DesktopByeDpiScanRuntime(
                    engine,
                    AutoCloseable {
                        stops.incrementAndGet()
                        if (!allowStop.get()) throw IOException("native stop refused")
                    },
                )
            },
            resolve = { InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 10)) as Inet4Address },
            idleNetwork = { true },
            cancelPendingNativeStart = {},
        )
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(byeDpiStrategyScan = scanner)
                    startByeDpiStrategyProbe("general")
                }
                awaitUi { byeDpiStrategyState.cleanupPending && !byeDpiStrategyState.running }
                val owner = checkNotNull(byeDpiStrategyReservation)
                SwingUtilities.invokeAndWait {
                    assertTrue(byeDpiStrategyBlocksConnection)
                    assertNotNull(byeDpiStrategyState.error)
                    assertNull(engineSwitch.registerCancellation("warp"))
                    startByeDpiStrategyProbe("telegram_lite")
                    assertSame(owner, byeDpiStrategyReservation)
                    assertEquals("general", byeDpiStrategyState.groupId)
                    stopByeDpiStrategyProbe()
                }
                awaitUi { !byeDpiStrategyState.running }
                assertSame(owner, byeDpiStrategyReservation)
                assertTrue(byeDpiStrategyState.cleanupPending)
                assertEquals(1, allocations.get())
                assertTrue(stops.get() >= 3)
                allowStop.set(true)
                SwingUtilities.invokeAndWait { stopByeDpiStrategyProbe() }
                awaitUi { !byeDpiStrategyBlocksConnection }
                SwingUtilities.invokeAndWait {
                    assertNull(byeDpiStrategyReservation)
                    assertFalse(byeDpiStrategyState.cleanupPending)
                    checkNotNull(engineSwitch.reserveIdleProbe()).close()
                }
            }
        } finally {
            allowStop.set(true)
            scanner.stopAndClose()
        }
    }

    @Test
    fun `foreign routing or wholly failed DNS reports reason and releases reservation without native allocation`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val idle = AtomicBoolean(false)
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { error("unverified network must not allocate") },
            resolve = { null },
            idleNetwork = idle::get,
            cancelPendingNativeStart = {},
        )
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(byeDpiStrategyScan = scanner)
                    startByeDpiStrategyProbe("general")
                }
                awaitUi { !byeDpiStrategyState.running && byeDpiStrategyReservation == null }
                assertTrue(byeDpiStrategyState.error.orEmpty().contains("сторонний VPN"))
                assertFalse(byeDpiStrategyBlocksConnection)
                idle.set(true)
                SwingUtilities.invokeAndWait { startByeDpiStrategyProbe("telegram_lite") }
                awaitUi { !byeDpiStrategyState.running && byeDpiStrategyReservation == null }
                assertTrue(byeDpiStrategyState.error.orEmpty().contains("DNS"))
                assertEquals("telegram_lite", byeDpiStrategyState.groupId)
                assertTrue(byeDpiStrategyState.results.isEmpty())
                assertFalse(byeDpiStrategyBlocksConnection)
            }
        } finally {
            scanner.stopAndClose()
        }
    }
}
