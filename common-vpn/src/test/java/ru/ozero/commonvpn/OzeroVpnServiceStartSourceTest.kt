package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OzeroVpnServiceStartSourceTest : OzeroVpnServiceSourceFixture() {
    @Test
    fun `StartSequenceCoordinator run в auto-mode идёт через autoCandidatesWithPreflight`() {
        val body = startSequenceSource.substringAfter("suspend fun run(explicit: Boolean = false)")
            .substringBefore("suspend fun engineNeedsCustomTun")
        assertTrue(
            body.contains("autoCandidatesWithPreflight("),
            "run обязан звать autoCandidatesWithPreflight в auto-mode — " +
                "fallback по priority + TCP-probe",
        )
        val hasShortFallback = body.contains("?: EngineId.BYEDPI")
        val hasDiagnosticIfElse = body.contains(
            "if (manualEngine != null) manualEngine else EngineId.BYEDPI",
        )
        assertFalse(
            hasShortFallback && !hasDiagnosticIfElse,
            "hardcoded fallback ?: EngineId.BYEDPI запрещён — только в diagnostic-пути",
        )
    }

    @Test
    fun `autoCandidatesWithPreflight вызывает plugin preflight с no-op protector`() {
        assertTrue(
            preflightSource.contains("plugin.preflight()") &&
                startSequenceSource.contains("StartCandidatePreflight(deps, state).filter(candidates)"),
            "autoCandidatesWithPreflight обязан брать EnginePreflight через plugin.preflight()",
        )
        val preflightFn = preflightSource
        assertTrue(
            preflightFn.contains("SocketProtector { _ -> true }"),
            "preflight использует no-op protector: TUN ещё не создан при preflight — " +
                "VpnService.protect() вернёт false и заблокирует все движки",
        )
        assertFalse(
            preflightFn.contains("protect(socket)"),
            "protect(socket) запрещён в preflight — TUN не создан, protect() вернёт false",
        )
    }

    @Test
    fun `StartSequenceCoordinator run вызывает awaitEngineReady ДО onEngineStarted — readiness gate`() {
        val body = startSequenceSource.substringAfter("suspend fun run(explicit: Boolean = false)")
            .substringBefore("suspend fun engineNeedsCustomTun")
        assertTrue(
            body.contains("awaitEngineReady("),
            "run обязан звать awaitEngineReady — readiness gate перед onEngineStarted",
        )
        val awaitIdx = body.indexOf("awaitEngineReady(")
        val onStartedIdx = body.indexOf("onEngineStarted(")
        assertTrue(
            awaitIdx in 0 until onStartedIdx,
            "awaitEngineReady должен идти ДО onEngineStarted — readiness gate. " +
                "awaitIdx=$awaitIdx, onStartedIdx=$onStartedIdx",
        )
    }

    @Test
    fun `awaitEngineReady обрабатывает ReadyResult Timeout логом — не маскирует как Ready`() {
        val body = startSequenceSource.substringAfter("private suspend fun awaitEngineReady(")
            .substringBefore("private suspend fun buildEngineConfig(")
        assertTrue(
            body.contains("awaitReady()"),
            "awaitEngineReady обязан звать plugin.awaitReady() — readiness signal",
        )
        assertTrue(
            body.contains("ReadyResult.Timeout"),
            "awaitEngineReady обязан проверять ReadyResult.Timeout — root fix #59: " +
                "без явного match на Timeout sealed class теряет point — компилятор не enforce exhaustiveness",
        )
        assertTrue(
            body.contains("PersistentLoggers.warn"),
            "Timeout обязан логироваться через PersistentLoggers.warn — попадание в boot.log для диагностики",
        )
    }

    @Test
    fun `manual-mode не зовёт autoCandidatesWithPreflight`() {
        val body = startSequenceSource.substringAfter("suspend fun run(explicit: Boolean = false)")
            .substringBefore("suspend fun engineNeedsCustomTun")
        assertTrue(
            body.contains("if (manualEngine != null)"),
            "manual-mode идёт прямым путём через buildEngineConfig — без preflight",
        )
        assertTrue(
            body.contains("autoCandidatesWithPreflight(settings, trafficMode)"),
            "auto-mode (manualEngine == null) идёт через autoCandidatesWithPreflight",
        )
    }

    @Test
    fun `autoCandidates итерирует engineAutoPriority при manualEngine null`() {
        val body = startSequenceSource.substringAfter("private suspend fun autoCandidates(")
            .substringBefore("private suspend fun autoCandidatesWithPreflight")
        assertTrue(
            body.contains("engineAutoPriority"),
            "autoCandidates обязан читать settings.engineAutoPriority для авто-режима",
        )
        assertTrue(
            startSequenceSource.contains("val effectiveSettings = settings ?: run") &&
                startSequenceSource.contains("Settings unavailable; startup aborted"),
            "При недоступных настройках запуск с дефолтами запрещён",
        )
        assertTrue(
            body.contains("buildEngineConfig("),
            "autoCandidates обязан звать buildEngineConfig — первый non-null = выбор",
        )
    }
}
