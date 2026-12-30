package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OzeroVpnServiceCleanupSourceTest : OzeroVpnServiceSourceFixture() {
    @Test
    fun `onDestroy не shutdown-ит singleton HealthMonitor`() {
        val body = source.substringAfter("override fun onDestroy()").substringBefore("\n}\n")
        assertFalse(
            body.contains("healthMonitor.shutdown()"),
            "HealthMonitor — @Singleton, его внутренний scope живёт всё время процесса. shutdown() " +
                "в onDestroy сделает scope cancelled навсегда → следующий connect не запустит probe → " +
                "DEGRADED badge никогда не покажется. Используй stop().",
        )
        assertTrue(
            body.contains("healthMonitor.stop()"),
            "onDestroy обязан вызвать healthMonitor.stop() — сбросит status в UNKNOWN и cancel " +
                "текущий probe job, не убивая сам scope.",
        )
    }

    @Test
    fun `anchors — все функции-границы существуют в источнике`() {
        listOf(
            "override fun onCreate()",
            "private var socketProtector",
            "override fun onStartCommand",
            "private fun startVpn()",
            "override fun onRevoke()",
            "override fun onDestroy()",
            "private fun engineExtras(",
        ).forEach { anchor ->
            assertTrue(source.contains(anchor), "Anchor потерян в OzeroVpnService.kt: '$anchor'")
        }
        listOf(
            "fun stopVpn(",
            "suspend fun performShutdown(",
            "private fun recordSessionEnd(",
        ).forEach { anchor ->
            assertTrue(shutdownSource.contains(anchor), "Anchor потерян в ShutdownCoordinator.kt: '$anchor'")
        }
        listOf(
            "suspend fun run(explicit: Boolean = false)",
            "suspend fun engineNeedsCustomTun",
            "private suspend fun awaitEngineReady(",
            "private suspend fun autoCandidatesWithPreflight",
            "private suspend fun autoCandidates",
            "private fun resolveTargetForUi(",
        ).forEach { anchor ->
            assertTrue(
                startSequenceSource.contains(anchor),
                "Anchor потерян в StartSequenceCoordinator.kt: '$anchor'",
            )
        }
        listOf("fun establishTun(", "suspend fun establishTunForEngine(").forEach { anchor ->
            assertTrue(tunSource.contains(anchor), "Anchor потерян в StartTunEstablisher.kt: '$anchor'")
        }
        listOf(
            "fun start()",
        ).forEach { anchor ->
            assertTrue(
                statsLoggerSource.contains(anchor),
                "Anchor потерян в TunnelStatsLogger.kt: '$anchor'",
            )
        }
        listOf(
            "fun buildTunBuilder(",
        ).forEach { anchor ->
            assertTrue(
                helperSource.contains(anchor),
                "Anchor потерян в TunBuilderHelper.kt: '$anchor'",
            )
        }
    }

    @Test
    fun `REVOKE_KILL_DELAY_MS не больше 1500ms — другой VPN не должен долго ждать освобождения slot`() {
        val regex = Regex("REVOKE_KILL_DELAY_MS\\s*=\\s*(\\d[\\d_]*)L")
        val m = regex.find(source) ?: error("REVOKE_KILL_DELAY_MS не найден")
        val ms = m.groupValues[1].replace("_", "").toLong()
        assertTrue(
            ms in 500L..1_500L,
            "REVOKE_KILL_DELAY_MS должен быть [500..1500]ms: меньше — shutdown не успеет, " +
                "больше — другой VPN (URnetwork и т.п.) ждёт слишком долго после revoke → " +
                "пользователь видит «зависание». Fact=$ms",
        )
    }

    @Test
    fun `startVpn waits for an external VPN to release its slot`() {
        assertTrue(
            source.contains("logActiveExternalVpn()"),
            "startVpn должен логировать внешний VPN для диагностики handoff.",
        )
        assertTrue(
            source.contains("EXTERNAL_VPN_RELEASE_DELAY_MS") &&
                startCoordinatorSource.contains("delay(deps.externalVpnReleaseDelayMs)"),
            "при внешнем VPN нужна короткая задержка перед establish для освобождения VPN slot.",
        )
    }

    @Test
    fun `onTaskRemoved НЕ переопределён — VPN обязан продолжать работу в фоне при swipe-close`() {
        assertTrue(
            !source.contains("override fun onTaskRemoved("),
            "OzeroVpnService НЕ должен переопределять onTaskRemoved.\n" +
                "Свайп приложения из recents = стандартное Android поведение: foreground VpnService " +
                "продолжает работать, TUN держится, индикатор ключа остаётся. Это ключевая UX-инвариант " +
                "VPN-приложений (WireGuard / AmneziaWG / ProtonVPN / OpenVPN — все так). " +
                "Юзер выключает VPN явно через переключатель в апп или системную шторку, не свайпом.\n" +
                "Регрессия: коммит d5284235 — " +
                "override onTaskRemoved → stopVpn ломал фон-режим: VPN ВЫКЛЮЧАЛСЯ от свайпа. " +
                "Никогда не возвращать.",
        )
    }

    @Test
    fun `establishTunForEngine excludeSelf true для всех движков без исключений`() {
        val body = tunSource
            .substringAfter("suspend fun establishTunForEngine(")
            .substringBefore("private fun captureTunIfaceName(")
        assertTrue(
            body.contains("excludeSelf = true"),
            "excludeSelf обязан быть true для ВСЕХ движков (включая WARP). " +
                "Причины: (1) ByeDPI/URnetwork outbound через TUN → loop без excludeSelf; " +
                "(2) WARP без addDisallowedApplication → Android не активирует per-app VPN mode → " +
                "self-traffic в TUN мешает AWG init → канал 'запустился' но трафик мёртв. " +
                "Регрессия 5a8089dd: excludeSelf=(engineId != WARP) ради IP-probe через TUN " +
                "сломал split tunnel ALL для всех движков (через auto-mode — WARP первый, " +
                "не fallback на ByeDPI/URnetwork при traffic-fail).",
        )
        assertFalse(
            body.contains("engineId == ") || body.contains("engineId != "),
            "establishTunForEngine не должен ветвиться по engineId — common-vpn не знает про движки. " +
                "Engine-specific поведение (IP-probe) выражается через EnginePlugin contract " +
                "(см. EngineWarp.ipProbeRoute override).",
        )
    }

    @Test
    fun `onCreate acquireLocks — WakeLock и WifiLock держат CPU и WiFi при screen off`() {
        val body = source
            .substringAfter("override fun onCreate()")
            .substringBefore("private fun observeKillswitchSetting()")
        assertTrue(
            body.contains("acquireLocks()"),
            "onCreate обязан звать acquireLocks() — без PARTIAL_WAKE_LOCK CPU засыпает при screen off, " +
                "native proxy (byedpi/hev) перестаёт обрабатывать пакеты → throughput падает. " +
                "Без WifiLock WiFi переходит в power-save → higher latency, packet drops.",
        )
        val superIdx = body.indexOf("super.onCreate()")
        val locksIdx = body.indexOf("acquireLocks()")
        assertTrue(
            superIdx in 0 until locksIdx,
            "acquireLocks() обязан быть ПОСЛЕ super.onCreate() — getSystemService недоступен до super",
        )
    }

    @Test
    fun `onDestroy releaseLocks — пара к acquireLocks`() {
        val body = source.substringAfter("override fun onDestroy()").substringBefore("\n}\n")
        assertTrue(
            body.contains("releaseLocks()"),
            "onDestroy обязан звать releaseLocks() — каждому acquire парный release при teardown. " +
                "Без release WakeLock leak → battery drain complaint от системы.",
        )
    }

    @Test
    fun `acquireLocks создаёт PARTIAL_WAKE_LOCK и WifiLock`() {
        assertTrue(
            source.contains("PowerManager.PARTIAL_WAKE_LOCK"),
            "acquireLocks обязан брать PARTIAL_WAKE_LOCK — CPU не засыпает при screen off",
        )
        assertTrue(
            source.contains("WIFI_MODE_FULL_LOW_LATENCY") || source.contains("WIFI_MODE_FULL_HIGH_PERF"),
            "acquireLocks обязан брать WifiLock — WiFi не переходит в power-save",
        )
    }
}
