package ru.ozero.app.di

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.OzeroApp
import ru.ozero.app.OzeroProcessKind
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.app.warp.WarpEngineService
import ru.ozero.engineurnetwork.UrnetworkSdkBridge.SubscriptionBalanceSnapshot
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AndroidStateRecoveryTest {
    @Test
    fun reopenedPreferencesKeepStrategySettingsAndIndependentUrnetworkHistory() {
        val app = RuntimeEnvironment.getApplication()
        val settings = StrategyTestSettings(
            concurrentLimit = 12,
            useCustomStrategies = true,
            customStrategies = "-K",
            evolutionMaxGenerations = 20,
        )
        StrategyTestModule.provideStrategyTestSettingsStore(app).save(settings)
        val day = LocalDate.of(2026, 3, 5)
        val history = UrnetworkModule.provideUrnetworkSharedTrafficHistory(app)
        history.record(100L, day)
        history.record(121L, day)
        val cached = UrnetworkModule.provideUrnetworkBalanceCache(app)
        val balance = SubscriptionBalanceSnapshot(80, 5, 120, 40, "basic", "local")
        cached.save(balance, 0.75, 4)

        val reopened = UrnetworkModule.provideUrnetworkBalanceCache(app)
        val restored = requireNotNull(reopened.load())
        assertEquals(balance, restored.snapshot)
        assertEquals(4L, restored.totalReferrals)
        assertEquals(0.75, restored.meanReliabilityWeight)
        reopened.clear()
        assertNull(cached.load())
        val traffic = UrnetworkModule.provideUrnetworkSharedTrafficHistory(app).loadLast30Days(day)
        assertEquals(21L, traffic.last().bytes)
        assertEquals(settings, StrategyTestModule.provideStrategyTestSettingsStore(app).load())
    }

    @Test
    @Config(sdk = [24])
    fun legacyApplicationReadsOnlyProcessNameBeforeTheFirstArgumentSeparator() {
        val application = OzeroApp()
        val process = OzeroApp::class.java.getDeclaredMethod("readProcessNameLegacy").apply { isAccessible = true }
        val name = process.invoke(application) as String?
        if (java.io.File("/proc/self/cmdline").canRead()) {
            assertTrue(!name.isNullOrEmpty())
            assertFalse(name.contains('\u0000'))
        } else {
            assertNull(name)
        }
        val kind = OzeroApp::class.java.getDeclaredMethod("currentProcessKind").apply { isAccessible = true }
        assertEquals(OzeroProcessKind.MAIN, kind.invoke(application))
    }

    @Test
    fun staleServiceCommandStopsOnlyItsOwnStartId() {
        val service = org.robolectric.Robolectric.buildService(WarpEngineService::class.java).create().get()
        val result = service.onStartCommand(null, 0, 27)
        val shadow = org.robolectric.Shadows.shadowOf(service)
        assertEquals(android.app.Service.START_NOT_STICKY, result)
        assertTrue(shadow.isStoppedBySelf)
        assertEquals(27, shadow.stopSelfId)
        assertFalse(shadow.isForegroundStopped)

        val coordinator = WarpEngineService::class.java.getDeclaredField("shutdownCoordinator")
            .apply { isAccessible = true }.get(service)
        val tasks = mutableListOf<String>()
        val capture: (String, () -> Unit) -> Unit = { name, _ -> tasks.add(name) }
        coordinator.javaClass.getDeclaredField("launchTask").apply { isAccessible = true }.set(coordinator, capture)
        assertFalse(service.onUnbind(null))
        assertTrue(shadow.isForegroundStopped)
        assertEquals(setOf("warp-runtime-watchdog", "warp-runtime-cleanup"), tasks.toSet())
    }
}
