package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OzeroVpnServiceLifecycleTest : OzeroVpnServiceSourceFixture() {
    @Test
    fun `onCreate переопределён и вызывает super`() {
        assertTrue(source.contains("override fun onCreate()"))
        val body = source.substringAfter("override fun onCreate()").substringBefore("private var socketProtector")
        assertTrue(body.contains("super.onCreate()"))
    }

    @Test
    fun `onCreate логирует before и after super`() {
        val body = source.substringAfter("override fun onCreate()").substringBefore("private var socketProtector")
        val beforeIdx = body.indexOf("onCreate before super")
        val superIdx = body.indexOf("super.onCreate()")
        val afterIdx = body.indexOf("onCreate after super")
        assertTrue(beforeIdx in 0 until superIdx && superIdx < afterIdx)
    }

    @Test
    fun `onStartCommand имеет entry-log`() {
        val body = source.substringAfter("override fun onStartCommand").substringBefore("private fun startVpn()")
        assertTrue(body.contains("onStartCommand action="))
    }

    @Test
    fun `onStartCommand guard на chainOrchestrator возвращает START_NOT_STICKY`() {
        val body = actionDispatcherSource.substringAfter("fun dispatch(").substringBefore("} catch")
        assertTrue(body.contains("isChainOrchestratorReady()"))
        val guardBlock = body
            .substringAfter("!isChainOrchestratorReady()")
            .substringBefore("when (action)")
        assertTrue(guardBlock.contains("stopSelf(startId)"))
        assertTrue(guardBlock.contains("NOT_STICKY"))
    }

    @Test
    fun `start coordinator loads HEV before running the accepted sequence`() {
        val wiring = source.substringAfter("private val startCoordinator").substringBefore("companion object")
        val entry = source.substringAfter("private fun startVpn(explicit: Boolean)")
            .substringBefore("private fun engineExtras()")
        val startBody = startCoordinatorSource.substringAfter("fun start(explicit: Boolean = false)")
            .substringBefore("private fun releaseStart(")
        assertTrue(wiring.contains("loadTunnelLibrary = {") && wiring.contains("hev.TProxyService.loadOnce()"))
        assertTrue(entry.contains("startCoordinator.start(explicit)"))
        val load = startBody.indexOf("deps.loadTunnelLibrary()")
        val sequence = startBody.indexOf("deps.startSequence(explicit)")
        assertTrue(load >= 0 && sequence > load, "HEV load must precede the accepted start sequence")
    }

    @Test
    fun `startVpn preload логирует thread name и main looper`() {
        val body = source.substringAfter("private val startCoordinator").substringBefore("companion object")
        val preloadIdx = body.indexOf("hev.TProxyService.loadOnce()")
        check(preloadIdx >= 0) { "preload missing" }
        val window = body.substring(maxOf(0, preloadIdx - 500), preloadIdx)
        assertTrue(window.contains("loadOnce begin"))
        assertTrue(window.contains("Thread.currentThread().name"))
        assertTrue(window.contains("Looper.myLooper()") && window.contains("Looper.getMainLooper()"))
    }

    @Test
    fun `startVpn preload логирует libraryLoaded после loadOnce`() {
        val body = source.substringAfter("private val startCoordinator").substringBefore("companion object")
        val preloadIdx = body.indexOf("hev.TProxyService.loadOnce()")
        check(preloadIdx >= 0) { "preload missing" }
        assertTrue(body.contains("isTunnelLibraryLoaded = { hev.TProxyService.libraryLoaded }"))
        assertTrue(startCoordinatorSource.contains("loadOnce done"))
        assertTrue(startCoordinatorSource.contains("isTunnelLibraryLoaded()"))
    }

    @Test
    fun `performShutdown stop order — chainOrchestrator ПЕРЕД tunnelGateway`() {
        val body = shutdownSource.substringAfter("suspend fun performShutdown(")
            .substringBefore("private fun recordSessionEnd(")
        val chainIdx = body.indexOf("chainOrchestrator.stop()")
        val nativeIdx = body.indexOf("tunnelGateway.stop()")
        assertTrue(
            chainIdx in 0 until nativeIdx,
            "chainOrchestrator.stop() (byedpi) ОБЯЗАН быть ПЕРЕД tunnelGateway.stop() (libhev). " +
                "Иначе libhev event-loop ждёт outstanding socks5 connections к byedpi → " +
                "TProxyStopService зависает > 3000ms → abandoned thread → reconnect deadlock на " +
                "libhev singleton.",
        )
    }

    @Test
    fun `performShutdown releases only its owned TUN after native stop and cancelled startup`() {
        val body = shutdownSource.substringAfter("suspend fun performShutdown(")
            .substringBefore("private fun recordSessionEnd(")
        val nativeIdx = body.indexOf("tunnelGateway.stop()")
        val closeIdx = body.indexOf("closeOwnedTun(interruptedStartup, nativeStopped)")
        assertTrue(body.contains("val ownedFd = state.tunFdRef.getAndSet(null) ?: return"))
        assertTrue(body.contains("nativeStopped.invokeOnCompletion"))
        assertTrue(body.contains("interruptedStartup.invokeOnCompletion { close() }"))
        assertTrue(body.contains("ownedFd.close()"))
        assertTrue(
            nativeIdx in 0 until closeIdx,
            "tunFd закрывается ПОСЛЕ tunnelGateway.stop() (libhev). Сначала kill byedpi → " +
                "libhev завершается на ECONNREFUSED → потом native stop → потом close fd.",
        )
    }

    @Test
    fun `stopVpn не force-killит процесс`() {
        val body = shutdownSource.substringAfter("fun stopVpn(").substringBefore("suspend fun performShutdown(")
        assertFalse(body.contains("processKiller.kill(Process.myPid())"))
    }

    @Test
    fun `onDestroy не force-killит процесс`() {
        val body = source.substringAfter("override fun onDestroy()").substringBefore("\n}\n")
        assertFalse(body.contains("processKiller.kill(Process.myPid())"))
    }

    @Test
    fun `onRevoke переопределён и вызывает stopVpn`() {
        val body = source.substringAfter("override fun onRevoke()").substringBefore("override fun onDestroy()")
        assertTrue(body.contains("stopVpn()"))
        assertTrue(body.contains("super.onRevoke()"))
    }

    @Test
    fun `onRevoke снимает foreground notification до асинхронного shutdown`() {
        val body = source.substringAfter("override fun onRevoke()").substringBefore("override fun onDestroy()")
        val removeForegroundIndex = body.indexOf("stopForeground(STOP_FOREGROUND_REMOVE)")
        val stopVpnIndex = body.indexOf("stopVpn()")

        assertTrue(removeForegroundIndex in 0 until stopVpnIndex)
    }

    @Test
    fun `onRevoke killит процесс с задержкой — освобождает VPN slot для других VPN apps`() {
        val body = source.substringAfter("override fun onRevoke()").substringBefore("override fun onDestroy()")
        assertTrue(
            body.contains("processKiller.kill(android.os.Process.myPid())"),
            "onRevoke ОБЯЗАН kill свой pid — иначе libgojni+VPN slot остаются заняты, " +
                "URnetwork-app/другой VPN не может стартовать. Только onRevoke (не stopVpn/onDestroy) — " +
                "потому что revoke = юзер явно выбрал другой VPN, фоновая работа Ozero не нужна.",
        )
        assertTrue(
            body.contains("postDelayed"),
            "kill обязан быть отложенным (postDelayed) чтобы stopVpn shutdown coroutines + " +
                "super.onRevoke() успели завершиться. Мгновенный kill теряет logs/состояние.",
        )
        assertTrue(
            body.contains("REVOKE_KILL_DELAY_MS"),
            "delay вынесен в константу REVOKE_KILL_DELAY_MS — чтобы тест мог его проверить + " +
                "не магическое число inline.",
        )
    }

    @Test
    fun `performShutdown использует stopSelf с latestStartId — не голый stopSelf`() {
        val body = shutdownSource.substringAfter("suspend fun performShutdown(")
            .substringBefore("private fun recordSessionEnd(")
        assertTrue(
            body.contains("stopSelfRequest(stopRequestStartId ?: latestStartIdProvider())"),
            "performShutdown обязан вызывать stopSelfRequest(latestStartIdProvider()), а не безаргументный. " +
                "stopSelf(startId) — no-op если пришёл новый intents, что исключает onDestroy при engine switch. " +
                "Голый stopSelf() безусловно планирует onDestroy → ForegroundServiceDidNotStartInTimeException.",
        )
        assertTrue(
            shutdownSource.contains("val stopRequestStartId = latestStartIdProvider()"),
        )
        assertFalse(
            body.contains(Regex("(?<!latestStartIdProvider\\(\\))\\bstopSelfRequest\\(\\)")),
            "performShutdown не должен содержать голый stopSelfRequest() без аргумента",
        )
    }

    @Test
    fun `onDestroy вызывает performShutdown с callStopSelf=false`() {
        val body = source.substringAfter("override fun onDestroy()").substringBefore("\n}\n")
        assertTrue(
            body.contains("shutdownCoord.performShutdown(callStopSelf = false)"),
            "onDestroy должен передавать callStopSelf=false — сервис уже умирает, " +
                "второй stopSelf() из onDestroy-пути не нужен и вреден.",
        )
    }

    @Test
    fun `onStartCommand обновляет latestStartId до обработки action`() {
        val body = actionDispatcherSource.substringAfter("fun dispatch(").substringBefore("} catch")
        val beforeWhen = body.substringBefore("when (action)")
        assertTrue(
            beforeWhen.contains("latestStartIdSetter(startId)"),
            "latestStartId.set(startId) обязан быть ДО when(intent?.action), " +
                "чтобы START_STICKY restart (action=null) тоже обновлял startId.",
        )
    }
}
