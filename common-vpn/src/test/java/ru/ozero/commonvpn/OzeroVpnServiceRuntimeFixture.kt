package ru.ozero.commonvpn

import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.PowerManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

abstract class OzeroVpnServiceRuntimeFixture {
    protected fun preparedService(
        settingsRepository: SettingsRepository? = null,
    ): OzeroVpnService {
        val controller = Robolectric.buildService(OzeroVpnService::class.java)
        val service = controller.get()
        service.setAtomicBoolean("ownsRuntime", true)
        val repo = settingsRepository ?: mockk<SettingsRepository>(relaxed = true).also {
            every { it.settings } returns flowOf(SettingsModel())
        }
        service.setDependency("runtimeFailureRouter", RuntimeFailureRouter())
        service.setDependency("settingsRepository", repo)
        service.setDependency("healthMonitor", HealthMonitor())
        service.setDependency("chainOrchestrator", mockk<ChainOrchestrator>(relaxed = true))
        service.setDependency("tunnelGateway", mockk<HevTunnelGateway>())
        return service
    }

    protected fun preparedServiceForRealDispatcher(): OzeroVpnService {
        val service = preparedService()
        val notificationFactory = mockk<OzeroNotificationFactory>(relaxed = true)
        every { notificationFactory.enterForeground(any()) } returns true
        service.setLazy("notificationFactory", notificationFactory)
        service.setDependency("chainOrchestrator", mockk<ChainOrchestrator>(relaxed = true))
        service.setDependency("tunnelController", TunnelController())
        return service
    }

    protected fun OzeroVpnService.destroyAndAwait() {
        onDestroy()
        runBlocking { assertTrue(ServiceTeardownBarrier.awaitIdle(10_000)) }
    }

    protected fun OzeroVpnService.callStopVpn() {
        val method = OzeroVpnService::class.java.getDeclaredMethod("stopVpn")
        method.isAccessible = true
        method.invoke(this)
    }

    protected fun OzeroVpnService.callStartVpn() {
        val method = OzeroVpnService::class.java.getDeclaredMethod("startVpn")
        method.isAccessible = true
        method.invoke(this)
    }

    protected fun OzeroVpnService.callRestartVpn() {
        val method = OzeroVpnService::class.java.getDeclaredMethod("restartVpn")
        method.isAccessible = true
        method.invoke(this)
    }

    protected fun OzeroVpnService.callObserveKillswitchSetting() {
        val method = OzeroVpnService::class.java.getDeclaredMethod("observeKillswitchSetting")
        method.isAccessible = true
        method.invoke(this)
    }

    internal fun OzeroVpnService.getStartCoordinatorDeps(): OzeroVpnServiceStartCoordinator.Dependencies {
        val coordinator = forceLazy("startCoordinator") as OzeroVpnServiceStartCoordinator
        val field = OzeroVpnServiceStartCoordinator::class.java.getDeclaredField("deps")
        field.isAccessible = true
        return field.get(coordinator) as OzeroVpnServiceStartCoordinator.Dependencies
    }

    protected fun OzeroVpnService.callAcquireLocks() {
        val method = OzeroVpnService::class.java.getDeclaredMethod("acquireLocks")
        method.isAccessible = true
        method.invoke(this)
    }

    protected fun OzeroVpnService.callReleaseLocks() {
        val method = OzeroVpnService::class.java.getDeclaredMethod("releaseLocks")
        method.isAccessible = true
        method.invoke(this)
    }

    protected fun OzeroVpnService.callEngineExtras(): String {
        val method = OzeroVpnService::class.java.getDeclaredMethod("engineExtras")
        method.isAccessible = true
        return method.invoke(this) as String
    }

    protected fun OzeroVpnService.callLogActiveExternalVpn(): Boolean {
        val method = OzeroVpnService::class.java.getDeclaredMethod("logActiveExternalVpn")
        method.isAccessible = true
        return method.invoke(this) as Boolean
    }

    @Suppress("UNCHECKED_CAST")
    protected fun OzeroVpnService.callRuntimeFailureHandler(engineId: EngineId, reason: String) {
        val field = OzeroVpnService::class.java.getDeclaredField("runtimeFailureHandler\$delegate")
        field.isAccessible = true
        val handler = (field.get(this) as Lazy<(EngineId, String) -> Unit>).value
        handler(engineId, reason)
    }

    protected fun OzeroVpnService.setDependency(name: String, value: Any) {
        val field = try {
            OzeroVpnService::class.java.getDeclaredField(name)
        } catch (_: NoSuchFieldException) {
            null
        }
        if (field != null) {
            field.isAccessible = true
            field.set(this, value)
            return
        }
        setLazy(name, value)
    }

    protected fun OzeroVpnService.setLazy(name: String, value: Any) {
        val field = OzeroVpnService::class.java.getDeclaredField("${name}\$delegate")
        field.isAccessible = true
        field.set(this, lazy { value })
    }

    protected fun OzeroVpnService.forceLazy(name: String): Any {
        val field = OzeroVpnService::class.java.getDeclaredField("${name}\$delegate")
        field.isAccessible = true
        return (field.get(this) as Lazy<*>).value as Any
    }

    protected fun OzeroVpnService.setAtomicBoolean(name: String, value: Boolean) {
        val field = OzeroVpnService::class.java.getDeclaredField(name)
        field.isAccessible = true
        (field.get(this) as AtomicBoolean).set(value)
    }

    protected fun OzeroVpnService.setAtomicInteger(name: String, value: Int) {
        val field = OzeroVpnService::class.java.getDeclaredField(name)
        field.isAccessible = true
        (field.get(this) as AtomicInteger).set(value)
    }

    protected fun OzeroVpnService.setAtomicReference(name: String, value: Any?) {
        val field = OzeroVpnService::class.java.getDeclaredField(name)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(this) as AtomicReference<Any?>).set(value)
    }

    protected fun OzeroVpnService.getAtomicReference(name: String): Any? {
        val field = OzeroVpnService::class.java.getDeclaredField(name)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return (field.get(this) as AtomicReference<Any?>).get()
    }

    protected fun NetworkCapabilities.trySetOwnerUid(uid: Int): Boolean {
        return runCatching {
            val method = NetworkCapabilities::class.java.getDeclaredMethod("setOwnerUid", Int::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(this, uid)
        }.isSuccess
    }

    protected fun OzeroVpnService.getAtomicBoolean(name: String): Boolean {
        val field = OzeroVpnService::class.java.getDeclaredField(name)
        field.isAccessible = true
        return (field.get(this) as AtomicBoolean).get()
    }

    protected fun OzeroVpnService.getAtomicInteger(name: String): Int {
        val field = OzeroVpnService::class.java.getDeclaredField(name)
        field.isAccessible = true
        return (field.get(this) as AtomicInteger).get()
    }

    protected fun OzeroVpnService.getVolatileBoolean(name: String): Boolean {
        val field = OzeroVpnService::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.getBoolean(this)
    }

    protected fun OzeroVpnService.getWakeLock(): PowerManager.WakeLock? {
        val field = OzeroVpnService::class.java.getDeclaredField("wakeLock")
        field.isAccessible = true
        return field.get(this) as PowerManager.WakeLock?
    }

    protected fun OzeroVpnService.getWifiLock(): WifiManager.WifiLock? {
        val field = OzeroVpnService::class.java.getDeclaredField("wifiLock")
        field.isAccessible = true
        return field.get(this) as WifiManager.WifiLock?
    }

    protected fun waitUntil(
        timeoutMs: Long = 500,
        stepMs: Long = 10,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) {
                return true
            }
            Thread.sleep(stepMs)
        }
        return condition()
    }
}
