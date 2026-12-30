package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OzeroVpnServiceTunSourceTest : OzeroVpnServiceSourceFixture() {
    @Test
    fun `statsLogger start вызывается безусловно независимо от engine в StartSequenceCoordinator`() {
        val body = startSequenceSource
            .substringAfter("suspend fun run(explicit: Boolean = false)")
            .substringBefore("suspend fun engineNeedsCustomTun")
        assertTrue(
            body.contains("statsLogger.start()"),
            "statsLogger.start() должен вызываться без условия engineNeedsCustomTun в run()",
        )
        val gateBeforeStats = body.substringBefore("statsLogger.start()")
        assertFalse(
            gateBeforeStats.contains("if (!usesCustomTun) deps.statsLogger.start") ||
                gateBeforeStats.contains("if (usesCustomTun) deps.statsLogger.start"),
            "Не должно быть гейта usesCustomTun перед statsLogger.start()",
        )
    }

    @Test
    fun `TunnelStatsLogger не вызывает TProxyGetStats — единый источник TunInterfaceStats`() {
        assertFalse(
            statsLoggerSource.contains("TProxyGetStats"),
            "TProxyGetStats — libhev-only API. Использовать TunInterfaceStats для всех движков",
        )
        assertTrue(
            statsLoggerSource.contains("TunInterfaceStats.readTunStats"),
            "TunnelStatsLogger обязан читать через TunInterfaceStats.readTunStats",
        )
    }

    @Test
    fun `tunIfaceNameRef объявлен AtomicReference String`() {
        assertTrue(
            source.contains("private val tunIfaceNameRef = AtomicReference<String?>(null)"),
            "Имя tun-интерфейса хранится в AtomicReference для thread-safe доступа из stats coroutine",
        )
    }

    @Test
    fun `tunIfaceNameRef сбрасывается в null в performShutdown finally`() {
        val body = shutdownSource
            .substringAfter("suspend fun performShutdown(")
            .substringBefore("private fun recordSessionEnd(")
        val finallyBlock = body.substringAfter("} finally {").substringBefore("companion object")
        assertTrue(
            finallyBlock.contains("state.tunIfaceNameRef.set(null)"),
            "performShutdown finally обязан сбрасывать tunIfaceNameRef — иначе stale имя в новой сессии вернёт чужие байты",
        )
    }

    @Test
    fun `establishTun сохраняет tunIfaceNameRef после establish — оба пути`() {
        assertTrue(
            tunSource.contains("captureTunIfaceName(before)"),
            "После establish() обоих путей (engineTun и обычный) должен вызываться captureTunIfaceName",
        )
        val callCount = tunSource.split("captureTunIfaceName(before)").size - 1
        assertTrue(
            callCount >= 2,
            "captureTunIfaceName должен вызываться в обоих establish — establishTun и establishTunForEngine. Найдено: $callCount",
        )
    }

    @Test
    fun `ACTION_START сбрасывает stopping до вызова startVpn`() {
        val body = actionDispatcherSource.substringAfter("fun dispatch(").substringBefore("private companion object")
        val startBlock = body.substringAfter("ACTION_START ->").substringBefore("}")
        assertTrue(
            startBlock.contains("clearStopping()"),
            "При ACTION_START обязан сбросить stopping=false до startVpn(), иначе если новый START " +
                "пришёл во время shutdown, startVpn() видит stopping=true и вызывает stopVpn() повторно.",
        )
    }

    @Test
    fun `startVpn не блокирует main thread runBlocking-ом`() {
        val body = source.substringAfter("private fun startVpn()").substringBefore("private fun engineExtras(")
        assertFalse(
            body.contains("runBlocking"),
            "startVpn не должен использовать runBlocking. settings и split-packages читаются " +
                "из serviceScope.launch (IO) через withTimeoutOrNull + first()/allowlistPackages().",
        )
    }

    @Test
    fun `StartSequenceCoordinator читает свежие settings и split-packages из IO scope`() {
        assertTrue(
            startSequenceSource.contains("settingsRepository.settings.first()"),
            "StartSequenceCoordinator обязан дочитывать settings.first() свежими — cold-start defaults сломают " +
                "custom DNS / split / hosts / winning-args.",
        )
        assertTrue(
            startSequenceSource.contains("splitTunnelRulesProvider.allowlistPackages()"),
            "StartSequenceCoordinator обязан читать allowlistPackages() свежими на каждый connect — иначе изменение " +
                "split-rules видно только со второго reconnect.",
        )
        assertTrue(
            startSequenceSource.contains("splitTunnelRulesProvider.blocklistPackages()"),
            "StartSequenceCoordinator обязан читать blocklistPackages() свежими на каждый connect.",
        )
        assertTrue(
            startSequenceSource.contains("withTimeoutOrNull"),
            "Чтение settings/split обязано быть под withTimeoutOrNull — DataStore corruption не " +
                "должен зависать VPN start.",
        )
    }

    @Test
    fun `onDestroy передаёт очистку процессному барьеру без блокировки Main`() {
        val body = source.substringAfter("override fun onDestroy()")
            .substringBefore("private fun releaseInstanceResources")
        assertFalse(body.contains("runBlocking"))
        assertTrue(body.contains("ServiceTeardownBarrier.launchTracked"))
        assertTrue(body.contains("inFlight.join()"))
        assertTrue(body.contains("if (inFlight.isCancelled) shutdownCoord.performShutdown"))
        assertTrue(body.contains("releaseInstanceResources()"))
    }
}
