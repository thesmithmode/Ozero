package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StartSequenceCoordinatorContractTest {

    private val source by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/StartSequenceCoordinator.kt")
        assertTrue(f.exists(), "StartSequenceCoordinator.kt не найден: $f")
        f.readText()
    }

    private val chainSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        File(moduleRoot, "src/main/java/ru/ozero/commonvpn/StartChainRuntime.kt").readText()
    }

    private val serviceSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/OzeroVpnService.kt")
        assertTrue(f.exists(), "OzeroVpnService.kt не найден: $f")
        f.readText()
    }

    private val tunSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/StartTunEstablisher.kt")
        assertTrue(f.exists(), "StartTunEstablisher.kt не найден: $f")
        f.readText()
    }

    @Test
    fun `companion exposes timeout константы`() {
        assertEquals(1_500L, StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS)
        assertEquals(30_000L, StartSequenceCoordinator.CHAIN_START_TIMEOUT_MS)
        assertEquals(7_000L, StartSequenceCoordinator.PREFLIGHT_HARD_TIMEOUT_MS)
    }

    @Test
    fun `multi-attempt engines have enough time without extending unrelated engine budgets`() {
        val budgets = mapOf(
            EngineId.OPERA to 75_000L,
            EngineId.MASQUE to 60_000L,
            EngineId.GFVPN to 310_000L,
        )
        budgets.forEach { (engine, timeout) ->
            assertEquals(timeout, StartSequenceCoordinator.chainStartTimeoutMs(engine))
        }
        EngineId.entries.filterNot { it in budgets }.forEach {
            assertEquals(30_000L, StartSequenceCoordinator.chainStartTimeoutMs(it))
        }
        assertTrue(source.contains("chainRuntime.establishTunAndChain("))
        assertTrue(source.contains("chainRuntime.routeTrafficForEngine("))
        assertTrue(chainSource.contains("withTimeoutOrNull(timeoutMs)"))
        assertTrue(chainSource.contains("if (bridge != null) BRIDGE_START_TIMEOUT_MS else 0L"))
    }

    @Test
    fun `extended startup policy keeps restart and switching deadlines above chain deadline`() {
        val budgets = mapOf(
            EngineId.OPERA to 100_000L,
            EngineId.MASQUE to 90_000L,
            EngineId.GFVPN to 540_000L,
        )
        for (engine in EngineId.entries) {
            val expected = budgets[engine]
            assertEquals(expected, EngineStartupBudget.restartTimeoutMs(engine))
            assertEquals(expected?.plus(20_000L), EngineStartupBudget.switchingTimeoutMs(engine))
            if (expected != null) {
                assertTrue(expected > EngineStartupBudget.chainTimeoutMs(engine))
            }
        }
        assertEquals(null, EngineStartupBudget.restartTimeoutMs(null))
        assertEquals(null, EngineStartupBudget.switchingTimeoutMs(null))
    }

    @Test
    fun `public API — run + engineNeedsCustomTun`() {
        listOf("suspend fun run(", "suspend fun engineNeedsCustomTun(").forEach { anchor ->
            assertTrue(source.contains(anchor), "API anchor потерян: '$anchor'")
        }
    }

    @Test
    fun `bundle classes objявлены — StartSequenceState и StartSequenceCollaborators`() {
        listOf(
            "class StartSequenceState(",
            "class StartSequenceCollaborators(",
        ).forEach { anchor ->
            assertTrue(source.contains(anchor), "Bundle anchor потерян: '$anchor'")
        }
    }

    @Test
    fun `coordinator не зависит от OzeroVpnService — тестируемость`() {
        assertTrue(
            !source.contains("OzeroVpnService"),
            "StartSequenceCoordinator не должен ссылаться на OzeroVpnService — нарушение модульности.",
        )
        val classDecl = source.substringAfter("class StartSequenceCoordinator(").substringBefore("{").trim()
        assertTrue(
            classDecl.contains("killswitchSetter: (Boolean) -> Unit") &&
                classDecl.contains("stopVpnRequest: () -> Unit"),
            "Coordinator зависит от callbacks, не от service напрямую. Decl:\n$classDecl",
        )
    }

    @Test
    fun `OzeroVpnService строит StartSequenceCoordinator через by lazy и вызывает run в startVpn`() {
        assertTrue(
            serviceSource.contains("startSequence: StartSequenceCoordinator by lazy {") &&
                serviceSource.contains("StartSequenceCoordinator("),
            "OzeroVpnService обязан инжектить startSequence через by lazy.",
        )
        assertTrue(
            serviceSource.contains("startSequence.run(explicit)"),
            "startVpn обязан передавать признак запуска в startSequence.run(explicit).",
        )
    }

    @Test
    fun `OzeroVpnService больше не имеет inline runStartSequence и related extracted методов`() {
        listOf(
            "private suspend fun runStartSequence",
            "private suspend fun autoCandidatesWithPreflight",
            "private suspend fun establishTunForEngine",
            "private fun establishTun(",
            "private fun pickActiveEngine",
            "private fun captureTunIfaceName",
            "private fun autoCandidates",
            "private fun buildEngineConfig",
            "private fun resolveTargetForUi",
            "private suspend fun startChain",
            "private suspend fun routeTrafficForEngine",
            "private suspend fun startNativeTunnel",
            "private suspend fun readSplitConfig",
            "private suspend fun awaitEngineReady",
            "private suspend fun engineNeedsCustomTun",
            "SETTINGS_READ_TIMEOUT_MS",
            "CHAIN_START_TIMEOUT_MS",
            "PREFLIGHT_HARD_TIMEOUT_MS",
        ).forEach { anchor ->
            assertTrue(
                !serviceSource.contains(anchor),
                "OzeroVpnService.kt не должен больше содержать '$anchor' — извлечено в StartSequenceCoordinator.",
            )
        }
    }

    @Test
    fun `run ветка killswitch строит instant lockdown TUN ДО pickAuto`() {
        val body = source.substringAfter("suspend fun run(").substringBefore("suspend fun engineNeedsCustomTun(")
        val killswitchIdx = body.indexOf("establishStartupLockdown(effectiveSettings, trafficMode, killswitch)")
        val pickIdx = body.indexOf("val picks = resolveEnginePicks(")
        assertTrue(killswitchIdx in 0 until pickIdx, "Killswitch lockdown TUN строится ДО auto pick.")
        val lockdown = source.substringAfter("private suspend fun establishStartupLockdown(")
            .substringBefore("private suspend fun resolveEnginePicks(")
        assertTrue(
            lockdown.contains("if (trafficMode != TrafficMode.TUN || !killswitch) return true") &&
                lockdown.contains("state.lockdownStartupFdRef.compareAndSet(null, fd)"),
            "Killswitch ветка обязана сохранять lockdownStartupFdRef.",
        )
    }

    @Test
    fun `proxy mode игнорирует Android killswitch и не строит lockdown TUN`() {
        val body = source.substringAfter("suspend fun run(").substringBefore("suspend fun engineNeedsCustomTun(")
        val tunKillswitchIdx = body.indexOf("establishStartupLockdown(")
        val setterIdx = body.indexOf("killswitchSetter(trafficMode == TrafficMode.TUN && killswitch)")
        assertTrue(
            setterIdx in 0 until tunKillswitchIdx,
            "Service-level killswitch должен получать effective значение до TUN lockdown.",
        )
        assertTrue(
            !body.contains("killswitchSetter(false)"),
            "Proxy mode не должен сбрасывать настройку killswitch; он только игнорирует её как effective flag.",
        )
    }

    @Test
    fun `run уважает stopping signal — early return перед каждой долгой операцией`() {
        val body = source.substringAfter("suspend fun run(").substringBefore("suspend fun engineNeedsCustomTun(")
        val stoppingChecks = body.split("state.stopping.get()").size - 1
        assertTrue(
            stoppingChecks >= 2,
            "run обязан проверять state.stopping минимум 2 раза (вход + между establish и chain). " +
                "Найдено: $stoppingChecks",
        )
    }

    @Test
    fun `run вызывает awaitEngineReady ДО onEngineStarted — readiness gate`() {
        val body = source.substringAfter("suspend fun run(").substringBefore("suspend fun engineNeedsCustomTun(")
        val awaitIdx = body.indexOf("awaitEngineReady(")
        val onStartedIdx = body.indexOf("onEngineStarted(")
        assertTrue(
            awaitIdx in 0 until onStartedIdx,
            "awaitEngineReady ОБЯЗАН быть ДО onEngineStarted — readiness gate. " +
                "awaitIdx=$awaitIdx, onStartedIdx=$onStartedIdx",
        )
    }

    @Test
    fun `autoCandidatesWithPreflight используется только в PROXY auto-mode`() {
        val runBody = source.substringAfter("suspend fun run(").substringBefore("suspend fun engineNeedsCustomTun(")
        val tunGateIdx = runBody.indexOf("if (trafficMode == TrafficMode.TUN)")
        val plainAutoIdx = runBody.indexOf("autoCandidates(settings, trafficMode)")
        val preflightIdx = runBody.indexOf("autoCandidatesWithPreflight(settings, trafficMode)")
        assertTrue(tunGateIdx >= 0, "TUN/PROXY gate не найден в run.")
        assertTrue(plainAutoIdx in tunGateIdx until preflightIdx, "TUN auto-mode должен идти без preflight.")
        assertTrue(preflightIdx > plainAutoIdx, "Preflight должен остаться только в PROXY ветке.")
    }

    @Test
    fun `proxy mode фильтрует auto и manual кандидатов по standalone proxy capability`() {
        assertTrue(
            source.contains("engineAllowedForTrafficMode(manualEngine, trafficMode)"),
            "manual engine в PROXY mode должен проходить capability gate до start().",
        )
        val autoBody = source.substringAfter("private suspend fun autoCandidates(")
            .substringBefore("private fun engineAllowedForTrafficMode(")
        assertTrue(
            autoBody.contains("engineAllowedForTrafficMode(id, trafficMode)"),
            "auto mode в PROXY mode обязан пропускать только движки с local proxy endpoint.",
        )
        val gateBody = source.substringAfter("private fun engineAllowedForTrafficMode(")
            .substringBefore("private suspend fun establishTunForEngine(")
        assertTrue(gateBody.contains("trafficMode == TrafficMode.TUN"))
        assertTrue(gateBody.contains("providesLocalSocksWithoutUpstream == true"))
    }

    @Test
    fun `establishTunForEngine использует excludeSelf = true`() {
        val body = tunSource.substringAfter("suspend fun establishTunForEngine(")
            .substringBefore("private fun captureTunIfaceName(")
        assertTrue(body.contains("TunBuilderConfigurator(packageName)"))
        assertTrue(
            body.contains("excludeSelf = true"),
            "establishTunForEngine обязан использовать excludeSelf=true для всех движков.",
        )
    }

    @Test
    fun `establishTunForEngine routes failure через watchdog and only stops on non-killswitch path`() {
        val body = tunSource.substringAfter("suspend fun establishTunForEngine(")
            .substringBefore("private fun captureTunIfaceName(")
        assertTrue(
            body.contains("handleEngineFailure(engineId, \"VPN slot"),
            "establishTunForEngine must still report engine failure through watchdog.",
        )
        assertTrue(
            body.contains("if (!deps.engineWatchdog.handleEngineFailure"),
            "establishTunForEngine must stop the VPN only when watchdog has not entered killswitch mode.",
        )
    }

    @Test
    fun `routeTrafficForEngine — TunFdAcceptor ветка через attachTun, иначе native tunnel`() {
        val body = chainSource.substringAfter("suspend fun routeTrafficForEngine(")
            .substringBefore("private suspend fun startNativeTunnel(")
        assertTrue(body.contains("engine is TunFdAcceptor"), "TunFdAcceptor проверка обязательна.")
        assertTrue(body.contains("attachTun(rawDupFd)"), "attachTun вызов обязателен.")
        assertTrue(body.contains("startNativeTunnel("), "Fallback на startNativeTunnel обязателен.")
    }

    @Test
    fun `run — onProbing вызывается ДО watchdog failure при no engine reachable — UI не застревает в Idle`() {
        val runBody = source.substringAfter("suspend fun run(explicit: Boolean = false)")
            .substringBefore("private suspend fun resolveEnginePicks(")
        val noPicksIdx = runBody.indexOf("if (picks.isEmpty()) {")
        val handleIdx = runBody.indexOf("handleNoEnginePicks(manualEngine, effectiveSettings)")
        assertTrue(noPicksIdx >= 0 && handleIdx > noPicksIdx, "run обязан делегировать пустые picks в обработчик")
        val failBlock = source.substringAfter("private suspend fun handleNoEnginePicks(")
            .substringBefore("private suspend fun startCandidates(")
        val probingIdx = failBlock.indexOf("tunnelController.onProbing(")
        val diedIdx = failBlock.indexOf("engineWatchdog.handleEngineFailure(")
        assertTrue(
            probingIdx >= 0,
            "run: при pick==null и targetForUi!=null обязан вызвать onProbing(targetForUi) " +
                "ДО handleEngineFailure — иначе TunnelController в Idle игнорирует Failed transition, " +
                "UI не показывает ошибку (invalid transition Idle→Failed).",
        )
        assertTrue(
            probingIdx < diedIdx,
            "onProbing обязан быть ДО handleEngineFailure. probingIdx=$probingIdx diedIdx=$diedIdx",
        )
    }

    @Test
    fun `auto-mode cascades to next candidate before terminal failure`() {
        val body = source.substringAfter("suspend fun run(").substringBefore("private suspend fun runSingleProxy(")
        assertTrue(
            body.contains("picks.forEachIndexed"),
            "auto-mode обязан перебирать все preflight-valid candidates, а не падать на первом runtime fail.",
        )
        assertTrue(
            body.contains("notifyFailure = manualEngine != null || isLast"),
            "непоследний auto candidate не должен вызывать terminal handleEngineFailure/stopVpnRequest.",
        )
        assertTrue(
            body.contains("resetAfterAutoCandidateFailure"),
            "после runtime fail auto-mode обязан сбросить transient state перед следующим candidate.",
        )
    }

    @Test
    fun `auto-mode TUN killswitch retry preserves active TUN until next candidate`() {
        val runBody = source.substringAfter("private suspend fun startCandidates(", missingDelimiterValue = "")
            .substringBefore("private suspend fun prepareNextCandidate(", missingDelimiterValue = "")
        val normalized = runBody.replace(Regex("\\s+"), " ")
        assertTrue(
            normalized.contains(
                "val preserveTunOnFailure = " +
                    "shouldPreserveTunOnAutoRetry(manualEngine, isLast, trafficMode, killswitch) || " +
                    "(trafficMode == TrafficMode.TUN && killswitch)",
            ),
            "TUN kill switch должен сохраняться и при окончательном отказе.",
        )
        val preserveBody = source
            .substringAfter("private fun shouldPreserveTunOnAutoRetry(", missingDelimiterValue = "")
            .substringBefore("private suspend fun autoCandidates(", missingDelimiterValue = "")
        assertTrue(
            preserveBody.contains(
                "manualEngine == null && !isLast && trafficMode == TrafficMode.TUN && killswitch",
            ),
            "non-final auto retry должен сохранять только effective TUN killswitch.",
        )
        assertTrue(
            runBody.substringAfter("startSingleEngineCandidate(", missingDelimiterValue = "")
                .substringBefore(")", missingDelimiterValue = "")
                .contains("preserveTunOnFailure = preserveTunOnFailure"),
            "runtime failure path обязан получать preserveTunOnFailure до attach/awaitReady ошибок.",
        )
        assertTrue(
            runBody.contains("prepareNextCandidate(pick.first, preserveTunOnFailure, settings, network, revision)"),
            "auto retry обязан передавать защиту при подготовке следующего candidate.",
        )
        val prepareBody = source
            .substringAfter("private suspend fun prepareNextCandidate(", missingDelimiterValue = "")
            .substringBefore("private suspend fun recordSuccessfulCandidate(", missingDelimiterValue = "")
        assertTrue(
            prepareBody.contains("resetAfterAutoCandidateFailure(engineId, preserveTunOnFailure)"),
            "reset между auto candidates не должен безусловно закрывать активный TUN при killswitch.",
        )
    }

    @Test
    fun `confirmed auto failure passes TUN protection to reset`() {
        val confirmedBody = source
            .substringAfter("private suspend fun retryConfirmedFailure(", missingDelimiterValue = "")
            .substringBefore("private suspend fun startSingleEngineCandidate(", missingDelimiterValue = "")
        assertTrue(
            confirmedBody.contains("val preserveTun = round.mode == TrafficMode.TUN && round.killswitch") &&
                confirmedBody.contains("resetAfterAutoCandidateFailure(engineId, preserveTun)"),
            "подтверждённый обрыв должен передавать защиту TUN в reset.",
        )
        assertEquals(2, Regex("chainRuntime\\.resetAfterAutoCandidateFailure\\(").findAll(source).count())
    }

    @Test
    fun `candidate routing and reset preserve protected TUN on failure`() {
        val candidateBody = source
            .substringAfter("private suspend fun startSingleEngineCandidate(", missingDelimiterValue = "")
            .substringBefore("private suspend fun runSingleProxy(", missingDelimiterValue = "")
        assertTrue(
            candidateBody.substringAfter("chainRuntime.routeTrafficForEngine(", missingDelimiterValue = "")
                .substringBefore(")", missingDelimiterValue = "")
                .replace(Regex("\\s+"), " ")
                .contains("notifyFailure, preserveTunOnFailure, routingEngineId"),
            "маршрутизация candidate должна получать защиту TUN при ошибке attach.",
        )
        val resetBody = chainSource
            .substringAfter("suspend fun resetAfterAutoCandidateFailure(", missingDelimiterValue = "")
            .substringBefore("private companion object", missingDelimiterValue = "")
        val guardedClose = "if (!preserveTunOnFailure) runCatching { state.tunFdRef.getAndSet(null)?.close() }"
        assertTrue(
            resetBody.contains(guardedClose),
            "killswitch retry обязан сохранять текущий TUN до establish следующего candidate.",
        )
        val routeBody = chainSource
            .substringAfter("suspend fun routeTrafficForEngine(", missingDelimiterValue = "")
            .substringBefore("private suspend fun startNativeTunnel(", missingDelimiterValue = "")
        assertTrue(
            routeBody.substringAfter("catch (t: Throwable)", missingDelimiterValue = "")
                .substringBefore("return when (result)", missingDelimiterValue = "")
                .contains(guardedClose) &&
                routeBody.substringAfter("is TunAttachResult.Failure ->", missingDelimiterValue = "")
                    .contains(guardedClose),
            "attachTun failure не должен открывать bypass gap при non-final auto killswitch retry.",
        )
    }

    @Test
    fun `killswitchSetter получает effective значение из settings и trafficMode`() {
        val body = source.substringAfter("suspend fun run(").substringBefore("suspend fun engineNeedsCustomTun(")
        assertTrue(
            body.contains("killswitchSetter(trafficMode == TrafficMode.TUN && killswitch)"),
            "run обязан проталкивать service-level effective killswitch, сохраняя пользовательский toggle для возврата в TUN.",
        )
    }
}
