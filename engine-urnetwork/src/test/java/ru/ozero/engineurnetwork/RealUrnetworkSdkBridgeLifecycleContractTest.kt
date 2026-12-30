package ru.ozero.engineurnetwork

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RealUrnetworkSdkBridgeLifecycleContractTest {

    private val source by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/engineurnetwork/RealUrnetworkSdkBridge.kt")
        assertTrue(f.exists(), "RealUrnetworkSdkBridge.kt не найден: $f")
        f.readText()
    }

    private val provideControlSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/engineurnetwork/UrnetworkProvideControl.kt")
        assertTrue(f.exists(), "UrnetworkProvideControl.kt не найден: $f")
        f.readText()
    }

    private val locationsSource by lazy {
        File(System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeLocations.kt").readText()
    }

    private val operationsSource by lazy {
        File(System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeOperations.kt").readText()
    }

    private val stateSource by lazy {
        File(System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeState.kt").readText()
    }

    private val callbackSource by lazy {
        File(System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeIoLoopCallback.kt").readText()
    }

    private val walletSource by lazy {
        File(System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeWalletSetup.kt").readText()
    }

    private fun boundedBlock(text: String, start: String, end: String): String {
        val startIndex = text.indexOf(start)
        check(startIndex >= 0 && text.indexOf(start, startIndex + start.length) < 0) {
            "Expected exactly one start marker: $start"
        }
        val bodyStart = startIndex + start.length
        val endIndex = text.indexOf(end, bodyStart)
        check(endIndex >= 0) { "Missing end marker: $end" }
        return text.substring(bodyStart, endIndex)
    }

    private fun performanceProfileBlock(): String {
        val owner = boundedBlock(
            operationsSource,
            "internal class UrnetworkBridgeProvide",
            "\n}\n\ninternal class UrnetworkBridgeTraffic",
        )
        return boundedBlock(owner, "    fun applyPerformanceProfile(", "\n    }")
    }

    @Test
    fun `bridge использует UrnetworkRuntime ensure (один manager на процесс)`() {
        assertTrue(
            source.contains("UrnetworkRuntime.ensure(app)"),
            "Bridge обязан использовать singleton Runtime — два NetworkSpaceManager = SIGABRT",
        )
        assertTrue(
            !source.contains("Sdk.newNetworkSpaceManager"),
            "Bridge НЕ должен создавать свой manager",
        )
    }

    @Test
    fun `Application context not Activity`() {
        assertTrue(source.contains("private val app: Application"))
    }

    @Test
    fun `attachTun валидирует fd и device state и double-attach`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private suspend fun cleanupOnFailure")
        assertTrue(attachBlock.contains("tunFd < 0") && attachBlock.contains("invalid fd"))
        assertTrue(attachBlock.contains("DeviceLocal not initialised"))
        assertTrue(attachBlock.contains("IoLoop already attached"))
        assertTrue(attachBlock.contains("catch (t: Throwable)") && attachBlock.contains("newIoLoop failed"))
    }

    @Test
    fun `attachTun setTunnelStarted true ПОСЛЕ newIoLoop`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private suspend fun cleanupOnFailure")
        val ioLoopIdx = attachBlock.indexOf("Sdk.newIoLoop")
        val tunnelStartedIdx = attachBlock.indexOf("setTunnelStarted(true)")
        assertTrue(ioLoopIdx >= 0 && tunnelStartedIdx >= 0)
        assertTrue(tunnelStartedIdx > ioLoopIdx)
    }

    @Test
    fun `start() не вызывает setTunnelStarted true`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        assertTrue(!startBlock.contains("setTunnelStarted(true)"))
    }

    @Test
    fun `attachTun регистрирует IoLoopDoneCallback который сбрасывает running через compareAndSet`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private suspend fun cleanupOnFailure")
        assertTrue(attachBlock.contains(".create(capturedDevice, ended)"))
        assertTrue(
            callbackSource.substringAfter("fun create(").contains("running.compareAndSet(true, false)"),
            "IoLoopDoneCallback обязан использовать compareAndSet чтобы отличить graceful stop " +
                "(running уже false) от crash (running всё ещё true). Без этого нельзя различить " +
                "ожидаемое завершение и SDK runtime crash (P32 audit).",
        )
    }

    @Test
    fun `onIoLoopDied callback присутствует в конструкторе`() {
        assertTrue(
            source.contains("private val onIoLoopDied: (String) -> Unit"),
            "RealUrnetworkSdkBridge обязан принимать onIoLoopDied callback — иначе TunnelController " +
                "не узнаёт о crash SDK runtime до тех пор пока peer watchdog не сработает (30s leak window).",
        )
    }

    @Test
    fun `IoLoopDoneCallback вызывает onIoLoopDied только при wasRunning`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private suspend fun cleanupOnFailure")
        assertTrue(attachBlock.contains(".create(capturedDevice, ended)"))
        val callbackStart = callbackSource.indexOf("IoLoopDoneCallback {")
        assertTrue(callbackStart >= 0, "IoLoopDoneCallback обязан присутствовать в attachTun")
        val callbackBodyStart = callbackStart + "IoLoopDoneCallback {".length
        var depth = 1
        var callbackEnd = callbackBodyStart
        while (callbackEnd < callbackSource.length && depth > 0) {
            when (callbackSource[callbackEnd]) {
                '{' -> depth++
                '}' -> depth--
            }
            callbackEnd++
        }
        assertEquals(0, depth, "Тело IoLoopDoneCallback должно быть закрыто")
        val callbackBody = callbackSource.substring(callbackBodyStart, callbackEnd - 1)
        assertTrue(
            callbackBody.contains("if (wasRunning)"),
            "IoLoopDoneCallback обязан вызывать onIoLoopDied ТОЛЬКО если compareAndSet вернул true — " +
                "иначе graceful stop (running уже false) ложно триггерит killswitch. Body=$callbackBody",
        )
        assertTrue(
            callbackBody.contains("onIoLoopDied("),
            "Callback обязан вызвать onIoLoopDied при detected crash. Body=$callbackBody",
        )
    }

    @Test
    fun `openConnectViewController вызывается в start а не в attachTun`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private suspend fun cleanupOnFailure")
        assertTrue(
            startBlock.contains("openConnectViewController"),
            "ConnectViewController открывается в start() — нужен для location picker до подключения",
        )
        assertTrue(
            !attachBlock.contains("openConnectViewController"),
            "attachTun не должен открывать ConnectViewController — он уже открыт в start()",
        )
    }

    @Test
    fun `runStartOnMain возвращает Failed если openConnectViewController вернул null — guard infinite peer search`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        val afterCvCheck = startBlock.substringAfter("openConnectViewController")
        assertTrue(
            afterCvCheck.contains("StartResult.Failed"),
            "runStartOnMain обязан возвращать StartResult.Failed если openConnectViewController null — " +
                "без этого running=true с null connectVc → peerCount() всегда 0 → бесконечный peer search",
        )
        assertTrue(
            afterCvCheck.contains("cleanupOnFailure"),
            "runStartOnMain обязан вызвать cleanupOnFailure() при null connectVc — иначе deviceRef утекает",
        )
    }

    @Test
    fun `attachTun вызывает connectBestAvailable через существующий connectVcRef`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private suspend fun cleanupOnFailure")
        assertTrue(
            attachBlock.contains("connectBestAvailable"),
            "P2P соединение не установится без connectBestAvailable в attachTun",
        )
        assertTrue(
            attachBlock.contains("connectVcRef.get()"),
            "connectBestAvailable должен вызываться через connectVcRef, не через новый объект",
        )
    }

    @Test
    fun `attachRelayTun не запускает consumer connect для relay dummy IoLoop`() {
        val attachTunEntry = source.substringAfter("override suspend fun attachTun")
            .substringBefore("override suspend fun attachRelayTun")
        val attachRelayEntry = source.substringAfter("override suspend fun attachRelayTun")
            .substringBefore("private suspend fun attachTun")
        val attachBlock = source.substringAfter("private suspend fun attachTun(")
            .substringBefore("private suspend fun cleanupOnFailure")
        assertTrue(
            attachTunEntry.contains("issueConsumerConnect = true"),
            "consumer attachTun должен сохранить connectBestAvailable для активного URnetwork engine.",
        )
        assertTrue(
            attachRelayEntry.contains("issueConsumerConnect = false"),
            "relay dummy IoLoop не должен запускать consumer route selection.",
        )
        assertTrue(
            attachBlock.contains("if (issueConsumerConnect)") &&
                attachBlock.contains("IoLoop fd=\$tunFd tunnelStarted relay attach"),
            "attachTunUnderLock должен явно разделять consumer attach и relay attach.",
        )
    }

    @Test
    fun `connect methods persist selected location only after successful connect`() {
        val connectToBlock = locationsSource.substringAfter("override fun connectTo(")
            .substringBefore("override fun connectBestAvailable()")
        assertTrue(
            connectToBlock.contains("runCatching { cv.connect(sdkLoc) }"),
            "connectTo must call connect before persisting location.",
        )
        assertTrue(
            connectToBlock.contains(".onSuccess {"),
            "connectTo must persist only on successful connect.",
        )
        assertTrue(
            connectToBlock.indexOf("cv.connect(sdkLoc)") < connectToBlock.indexOf("persistConnectLocation(sdkLoc)"),
            "connectTo must persist after connect succeeds.",
        )

        val bestBlock = locationsSource.substringAfter("override fun connectBestAvailable()")
            .substringBefore("override fun selectedLocation()")
        assertTrue(
            bestBlock.contains("runCatching { cv.connectBestAvailable() }"),
            "connectBestAvailable must call connect before persisting location.",
        )
        assertTrue(
            bestBlock.contains(".onSuccess {"),
            "connectBestAvailable must persist only on successful connect.",
        )
        val connectIndex = bestBlock.indexOf("cv.connectBestAvailable()")
        val persistIndex = bestBlock.indexOf("persistLocalConnectLocation(bestAvailableConnectLocation())")
        assertTrue(connectIndex < persistIndex, "connectBestAvailable must persist after connect succeeds.")
        assertTrue(
            !bestBlock.contains("persistConnectLocation(bestAvailableConnectLocation())"),
            "connectBestAvailable must not write synthetic Best Available back into DeviceLocal.",
        )
    }

    @Test
    fun `stop() не закрывает device пока IoLoop активен — SIGABRT guard`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(").substringBefore("private fun closeDevice")
        assertTrue(
            stopBlock.contains("hadLoop") || stopBlock.contains("IoLoop still running"),
            "device.close() в stop() при активном IoLoop = use-after-free → SIGABRT на Nubia/RedMagic",
        )
    }

    @Test
    fun `IoLoopDoneCallback закрывает device после завершения IoLoop`() {
        val attachBlock = source.substringAfter("private suspend fun attachTunUnderLock(")
            .substringBefore("private suspend fun cleanupOnFailure")
        assertTrue(attachBlock.contains("::closeDevice"))
        assertTrue(
            callbackSource.substringAfter("fun create(").contains("closeDevice"),
            "device должен закрываться в IoLoopDoneCallback, не в stop()",
        )
    }

    @Test
    fun `stop() освобождает connectVcRef с disconnect и close`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(").substringBefore("private fun closeDevice")
        assertTrue(stopBlock.contains("connectVcRef.getAndSet(null)"))
        assertTrue(stopBlock.contains("vc.disconnect()"))
        assertTrue(stopBlock.contains("vc.close()"))
    }

    @Test
    fun `stop() закрывает walletVcRef — SDK освобождает Sub listeners при close VC`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(").substringBefore("private fun closeDevice")
        assertTrue(
            stopBlock.contains("walletVcRef.getAndSet(null)"),
            "stopUnderLock обязан забирать walletVcRef.getAndSet(null) — иначе sticky ref + " +
                "addUnpaidByteCountListener Sub утекает до конца процесса. " +
                "Pattern: walletVc.close() освобождает Sub'ы (upstream WalletViewModel.kt:522-526).",
        )
    }

    @Test
    fun `stop() очищает ioLoop через runCatching`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(").substringBefore("private fun closeDevice")
        assertTrue(source.substringAfter("override suspend fun stop()").substringBefore("private suspend fun stopUnderLock").contains("running.set(false)"))
        assertTrue(stopBlock.contains("ioLoopRef.getAndSet(null)"))
        val runCatchingCount = stopBlock.split("runCatching").size - 1
        assertTrue(runCatchingCount >= 2, "Каждый close() в runCatching, found=$runCatchingCount")
    }

    @Test
    fun `stop сохраняет владение SDK при отмене вызывающей корутины`() {
        val stopBlock = source.substringAfter("override suspend fun stop()").substringBefore("private suspend fun stopUnderLock")
        val nonCancellable = stopBlock.indexOf("withContext(NonCancellable)")
        val mutex = stopBlock.indexOf("lifecycleMutex.withLock")
        val cleanup = stopBlock.indexOf("stopUnderLock()")
        assertTrue(nonCancellable >= 0 && mutex > nonCancellable && cleanup > mutex)
    }

    @Test
    fun `stopUnderLock финально сбрасывает running после cleanup`() {
        assertTrue(source.substringAfter("private suspend fun stopUnderLock()").substringBefore("private suspend fun closeSessionUnderLock").contains("closeSessionUnderLock(releaseRuntime = true)"))
        val stopUnderLockBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        val cleanupIdx = stopUnderLockBlock.indexOf("withTimeoutOrNull(STOP_TIMEOUT_MS)")
        val finallyIdx = stopUnderLockBlock.indexOf("finally")
        val runningSetFalseIdx = stopUnderLockBlock.lastIndexOf("running.set(false)")
        assertTrue(
            cleanupIdx >= 0 && finallyIdx > cleanupIdx && runningSetFalseIdx > finallyIdx,
            "stopUnderLock обязан финально сбрасывать running=false после cleanup под lifecycleMutex — " +
                "иначе late running=true из non-cancellable start переживает очистку refs.",
        )
    }

    @Test
    fun `все JNI-методы гейтятся через running get() — SIGABRT guard на UI poll vs teardown race`() {
        val gatedMethods = listOf(
            "connectTo", "connectBestAvailable",
            "selectedLocation", "selectedLocationInfo",
            "openLocationsViewController",
            "applyPerformanceProfile",
            "peerCount", "fetchTransferStats",
        )
        for (method in gatedMethods) {
            val owner = when (method) {
                "openLocationsViewController" -> source
                "applyPerformanceProfile", "fetchTransferStats" -> operationsSource
                else -> locationsSource
            }
            val body = if (method == "applyPerformanceProfile") {
                performanceProfileBlock()
            } else {
                boundedBlock(owner, "    override fun $method(", "\n    }")
            }
            val jniAccess = when (method) {
                "openLocationsViewController" -> "?.openLocationsViewController()"
                "applyPerformanceProfile" -> "deviceRef.get()"
                "fetchTransferStats" -> "walletVcRef.get()"
                else -> "connectVcRef.get()"
            }
            assertTrue(
                body.indexOf("running.get()") in 0 until body.indexOf(jniAccess),
                "Метод $method обязан проверять running.get() ДО любого JNI вызова. " +
                    "Race window: UI VM polls bridge.$method во время engine teardown → " +
                    "JNI входит в Go-объект который тушит другой поток → SIGABRT в gcWriteBarrier. " +
                    "Body=${body.take(300)}",
            )
        }
    }

    @Test
    fun `provider operations delegate to the guarded owner with shared session state`() {
        assertTrue(stateSource.contains("UrnetworkProvideControl(deviceRef, running)"))
        val methods = listOf(
            "setProvidePaused", "isProvidePaused", "setProvideControlMode", "setProvideNetworkMode",
        )
        for ((index, method) in methods.withIndex()) {
            val nextMethod = methods.getOrNull(index + 1) ?: "relayDiagnostics"
            val block = boundedBlock(operationsSource, "override fun $method(", "override fun $nextMethod(")
            assertTrue(block.contains("provideControl.$method("), "$method must delegate to provide control")
        }
        val guard = boundedBlock(provideControlSource, "private inline fun guardedRun(", "fun setProvidePaused(")
        assertTrue(guard.indexOf("!running.get()") in 0 until guard.indexOf("runCatching(block)"))
        for (method in listOf("setProvidePaused", "setProvideControlMode", "setProvideNetworkMode")) {
            val end = when (method) {
                "setProvidePaused" -> "fun isProvidePaused("
                "setProvideControlMode" -> "fun setProvideNetworkMode("
                else -> "private companion object"
            }
            val block = boundedBlock(provideControlSource, "fun $method(", end)
            assertTrue(block.contains("guardedRun("), "$method must use the running guard")
        }
        val paused = boundedBlock(provideControlSource, "fun isProvidePaused(", "fun setProvideControlMode(")
        assertTrue(paused.indexOf("!running.get()") in 0 until paused.indexOf("deviceRef.get()"))
    }

    @Test
    fun `applyPerformanceProfile AUTO allowDirect очищает runtime profile`() {
        val block = performanceProfileBlock()
        val autoBlock = boundedBlock(block, "windowType == UrnetworkWindowType.AUTO && allowDirect", "return")

        assertTrue(
            autoBlock.contains("device.performanceProfile = null"),
            "AUTO+allowDirect обязан очищать ранее выставленный runtime profile, иначе UI/DataStore " +
                "показывают Auto, а активная сессия остаётся на прошлом QUALITY/SPEED профиле.",
        )
    }

    @Test
    fun `attachTun сериализуется через lifecycleMutex — guard на race со stop`() {
        val attachOuterBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private suspend fun attachTunUnderLock")
        assertTrue(
            attachOuterBlock.contains("lifecycleMutex.withLock"),
            "attachTun обязан брать lifecycleMutex.withLock перед делегацией в attachTunUnderLock — " +
                "иначе concurrent stop() закрывает device/connectVc/ioLoop пока attachTun дёргает Sdk.newIoLoop. " +
                "Race window: stopUnderLock освобождает refs → attachTunUnderLock ставит ioLoopRef поверх — " +
                "висячий loop без device → SIGABRT в Go-runtime на следующий poll.",
        )
        assertTrue(
            attachOuterBlock.contains("attachJobRef.set(myJob)"),
            "attachTun обязан регистрировать свой Job в attachJobRef — иначе stop() не сможет cancel'ить " +
                "in-flight attachTun для освобождения lifecycleMutex.",
        )
        assertTrue(
            attachOuterBlock.contains("attachJobRef.compareAndSet(myJob, null)"),
            "attachTun обязан очищать attachJobRef в finally — иначе stale Job-ref после успешного attachTun.",
        )
    }

    @Test
    fun `stop отменяет in-flight attachTun ДО lifecycleMutex withLock`() {
        val stopBlock = source.substringAfter("override suspend fun stop()")
            .substringBefore("private suspend fun stopUnderLock")
        val attachCancelIdx = stopBlock.indexOf("attachJobRef.getAndSet(null)")
        val withLockIdx = stopBlock.indexOf("lifecycleMutex.withLock")
        assertTrue(
            attachCancelIdx in 0 until withLockIdx,
            "attachJobRef.getAndSet(null) с cancel обязан быть ДО lifecycleMutex.withLock — иначе stop " +
                "висит за timeout пока attachTun держит mutex с blocking Sdk.newIoLoop. " +
                "Симптом: stop timed out after Xms — refs cleared, зомби IoLoop остался жив.",
        )
    }

    @Test
    fun `start и stop сериализуются через lifecycleMutex`() {
        assertTrue(
            stateSource.contains("val lifecycleMutex = Mutex()") &&
                source.contains("private val lifecycleMutex = state.lifecycleMutex") &&
                source.contains("lifecycleMutex.withLock"),
            "start/stop обязан проходить через lifecycleMutex. Concurrent start+stop = " +
                "race на deviceRef/ioLoopRef → потерянные refs → Go-runtime leak → SIGABRT на следующий init.",
        )
    }

    @Test
    fun `payoutWalletSetup configure вызывается после walletVc start с walletAddress`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        assertTrue(
            startBlock.contains("walletSetup.startWalletSetup(device, walletAddress)") &&
                walletSource.substringAfter("fun startWalletSetup(").substringBefore("private fun ownsWalletSetup")
                    .contains("setupWalletControllerAndPipeline(device, walletAddress, generation)") &&
                walletSource.substringAfter("private suspend fun setupWalletControllerAndPipeline(")
                    .let { it.indexOf("walletVc.start()") in 0 until it.indexOf("payoutWalletSetup.configure(walletVcStarted, walletAddress)") },
            "runStartOnMain обязан вызвать payoutWalletSetup.configure(...) после walletVc.start()",
        )
        assertTrue(
            source.contains("private val payoutWalletSetup = UrnetworkPayoutWalletSetup()") &&
                source.contains("state, sharingTrafficLogged, payoutWalletSetup,"),
            "Bridge обязан держать UrnetworkPayoutWalletSetup helper — иначе single-source-of-truth " +
                "для payout wallet setup ломается (детали в UrnetworkPayoutWalletSetup.kt).",
        )
    }

    @Test
    fun `setPreferredLocation сохраняет UrnetworkLocationSelection через normalized`() {
        assertTrue(
            locationsSource.contains("override fun setPreferredLocation(selection: UrnetworkLocationSelection?)"),
            "Bridge обязан принимать UrnetworkLocationSelection (country+region+city), не код страны — " +
                "иначе region/city не передаются в SDK.",
        )
        val body = locationsSource.substringAfter("override fun setPreferredLocation(selection: UrnetworkLocationSelection?)")
            .substringBefore("override fun connectPreferredLocation")
        assertTrue(
            body.contains("preferredLocationRef.set"),
            "setPreferredLocation обязан сохранять selection в preferredLocationRef для использования " +
                "в connectByPreferredLocation после attachTun.",
        )
        assertTrue(
            body.contains("normalized()"),
            "setPreferredLocation обязан вызывать selection.normalized() — иначе пустые/невалидные " +
                "country codes попадут в connect matching и сорвут поиск.",
        )
    }

    @Test
    fun `preferredLocationConnector connect вызывается в attachTun под running guard`() {
        val helperField =
            "val preferredLocationConnector = UrnetworkPreferredLocationConnector(bridgeScope)"
        assertTrue(
            stateSource.contains(helperField) && source.contains("private val preferredLocationConnector = state.preferredLocationConnector"),
            "Bridge обязан держать UrnetworkPreferredLocationConnector helper — иначе single-source-of-truth " +
                "для preferred-location matcher ломается (детали в UrnetworkPreferredLocationConnector.kt).",
        )
        assertTrue(
            source.contains("preferredLocationConnector.connect("),
            "Bridge обязан вызывать preferredLocationConnector.connect(...) для user-selected region/city " +
                "после attachTun — иначе hierarchical matcher не активируется.",
        )
    }
}
