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
            .substringBefore("private fun cleanupOnFailure")
        assertTrue(attachBlock.contains("tunFd < 0") && attachBlock.contains("invalid fd"))
        assertTrue(attachBlock.contains("DeviceLocal not initialised"))
        assertTrue(attachBlock.contains("IoLoop already attached"))
        assertTrue(attachBlock.contains("catch (t: Throwable)") && attachBlock.contains("newIoLoop failed"))
    }

    @Test
    fun `attachTun setTunnelStarted true ПОСЛЕ newIoLoop`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private fun cleanupOnFailure")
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
            .substringBefore("private fun cleanupOnFailure")
        assertTrue(attachBlock.contains("IoLoopDoneCallback"))
        assertTrue(
            attachBlock.contains("running.compareAndSet(true, false)"),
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
            .substringBefore("private fun cleanupOnFailure")
        val callbackStart = attachBlock.indexOf("IoLoopDoneCallback {")
        assertTrue(callbackStart >= 0, "IoLoopDoneCallback обязан присутствовать в attachTun")
        val callbackBodyStart = callbackStart + "IoLoopDoneCallback {".length
        var depth = 1
        var callbackEnd = callbackBodyStart
        while (callbackEnd < attachBlock.length && depth > 0) {
            when (attachBlock[callbackEnd]) {
                '{' -> depth++
                '}' -> depth--
            }
            callbackEnd++
        }
        assertEquals(0, depth, "Тело IoLoopDoneCallback должно быть закрыто")
        val callbackBody = attachBlock.substring(callbackBodyStart, callbackEnd - 1)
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
            .substringBefore("private fun cleanupOnFailure")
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
            .substringBefore("private fun cleanupOnFailure")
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
            .substringBefore("private fun cleanupOnFailure")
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
        val connectToBlock = source.substringAfter("override fun connectTo(")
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

        val bestBlock = source.substringAfter("override fun connectBestAvailable()")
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
        val stopBlock = source.substringAfter("override suspend fun stop").substringBefore("override fun isRunning")
        assertTrue(
            stopBlock.contains("hadLoop") || stopBlock.contains("IoLoop still running"),
            "device.close() в stop() при активном IoLoop = use-after-free → SIGABRT на Nubia/RedMagic",
        )
    }

    @Test
    fun `IoLoopDoneCallback закрывает device после завершения IoLoop`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private fun cleanupOnFailure")
        assertTrue(
            attachBlock.contains("closeDevice"),
            "device должен закрываться в IoLoopDoneCallback, не в stop()",
        )
    }

    @Test
    fun `stop() освобождает connectVcRef с disconnect и close`() {
        val stopBlock = source.substringAfter("override suspend fun stop").substringBefore("override fun isRunning")
        assertTrue(stopBlock.contains("connectVcRef.getAndSet(null)"))
        assertTrue(stopBlock.contains("vc.disconnect()"))
        assertTrue(stopBlock.contains("vc.close()"))
    }

    @Test
    fun `stop() закрывает walletVcRef — SDK освобождает Sub listeners при close VC`() {
        val stopBlock = source.substringAfter("override suspend fun stop").substringBefore("override fun isRunning")
        assertTrue(
            stopBlock.contains("walletVcRef.getAndSet(null)"),
            "stopUnderLock обязан забирать walletVcRef.getAndSet(null) — иначе sticky ref + " +
                "addUnpaidByteCountListener Sub утекает до конца процесса. " +
                "Pattern: walletVc.close() освобождает Sub'ы (upstream WalletViewModel.kt:522-526).",
        )
    }

    @Test
    fun `stop() очищает ioLoop через runCatching`() {
        val stopBlock = source.substringAfter("override suspend fun stop").substringBefore("override fun isRunning")
        assertTrue(stopBlock.contains("running.set(false)"))
        assertTrue(stopBlock.contains("ioLoopRef.getAndSet(null)"))
        val runCatchingCount = stopBlock.split("runCatching").size - 1
        assertTrue(runCatchingCount >= 2, "Каждый close() в runCatching, found=$runCatchingCount")
    }

    @Test
    fun `stop сохраняет владение SDK при отмене вызывающей корутины`() {
        val stopBlock = source.substringAfter("override suspend fun stop").substringBefore("override fun isRunning")
        val nonCancellable = stopBlock.indexOf("withContext(NonCancellable)")
        val mutex = stopBlock.indexOf("lifecycleMutex.withLock")
        val cleanup = stopBlock.indexOf("stopUnderLock()")
        assertTrue(nonCancellable >= 0 && mutex > nonCancellable && cleanup > mutex)
    }

    @Test
    fun `stopUnderLock финально сбрасывает running после cleanup`() {
        val stopUnderLockBlock = source.substringAfter("private suspend fun stopUnderLock()")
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
            val signature = "override (?:suspend )?fun $method"
            val regex = Regex(signature)
            val match = regex.find(source) ?: error("Не найден метод $method")
            val body = source.substring(match.range.last + 1).take(400)
            assertTrue(
                body.contains("running.get()") || body.contains("!running.get()"),
                "Метод $method обязан проверять running.get() ДО любого JNI вызова. " +
                    "Race window: UI VM polls bridge.$method во время engine teardown → " +
                    "JNI входит в Go-объект который тушит другой поток → SIGABRT в gcWriteBarrier. " +
                    "Body=${body.take(300)}",
            )
        }
    }

    @Test
    fun `provider operations delegate to the guarded owner with shared session state`() {
        assertTrue(source.contains("UrnetworkProvideControl(deviceRef, running)"))
        val methods = listOf(
            "setProvidePaused", "isProvidePaused", "setProvideControlMode", "setProvideNetworkMode",
        )
        for (method in methods) {
            val block = source.substringAfter("override fun $method(").substringBefore("override fun ")
            assertTrue(block.contains("provideControl.$method("), "$method must delegate to provide control")
        }
        val guard = provideControlSource.substringAfter("private inline fun guardedRun(")
            .substringBefore("fun setProvidePaused(")
        assertTrue(guard.indexOf("!running.get()") in 0 until guard.indexOf("runCatching(block)"))
        for (method in listOf("setProvidePaused", "setProvideControlMode", "setProvideNetworkMode")) {
            val block = provideControlSource.substringAfter("fun $method(").substringBefore("\n    fun ")
            assertTrue(block.contains("guardedRun("), "$method must use the running guard")
        }
        val paused = provideControlSource.substringAfter("fun isProvidePaused(")
            .substringBefore("fun setProvideControlMode(")
        assertTrue(paused.indexOf("!running.get()") in 0 until paused.indexOf("deviceRef.get()"))
    }

    @Test
    fun `applyPerformanceProfile AUTO allowDirect очищает runtime profile`() {
        val block = source.substringAfter("override fun applyPerformanceProfile(")
            .substringBefore("override fun peerCount")
        val autoBlock = block.substringAfter("windowType == UrnetworkWindowType.AUTO && allowDirect")
            .substringBefore("return")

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
            source.contains("private val lifecycleMutex = Mutex()") &&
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
            startBlock.contains("payoutWalletSetup.configure("),
            "runStartOnMain обязан вызвать payoutWalletSetup.configure(...) после walletVc.start()",
        )
        assertTrue(
            source.contains("private val payoutWalletSetup = UrnetworkPayoutWalletSetup()"),
            "Bridge обязан держать UrnetworkPayoutWalletSetup helper — иначе single-source-of-truth " +
                "для payout wallet setup ломается (детали в UrnetworkPayoutWalletSetup.kt).",
        )
    }

    @Test
    fun `setPreferredLocation сохраняет UrnetworkLocationSelection через normalized`() {
        assertTrue(
            source.contains("override fun setPreferredLocation(selection: UrnetworkLocationSelection?)"),
            "Bridge обязан принимать UrnetworkLocationSelection (country+region+city), не код страны — " +
                "иначе region/city не передаются в SDK.",
        )
        val body = source.substringAfter("override fun setPreferredLocation(selection: UrnetworkLocationSelection?)")
            .substringBefore("override fun openLocationsViewController")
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
            "private val preferredLocationConnector = UrnetworkPreferredLocationConnector(bridgeScope)"
        assertTrue(
            source.contains(helperField),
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
