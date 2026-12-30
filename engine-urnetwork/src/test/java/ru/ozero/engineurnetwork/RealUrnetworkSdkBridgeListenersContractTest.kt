package ru.ozero.engineurnetwork

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class RealUrnetworkSdkBridgeListenersContractTest {

    private val source by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/engineurnetwork/RealUrnetworkSdkBridge.kt")
        assertTrue(f.exists(), "RealUrnetworkSdkBridge.kt не найден: $f")
        f.readText()
    }

    private val locationsSource by lazy {
        File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeLocations.kt",
        ).readText()
    }

    private val stateSource by lazy {
        File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeState.kt",
        ).readText()
    }

    @Test
    fun `contractStatusListener attach в start path и detach в stopUnderLock`() {
        assertTrue(
            source.contains("private val contractStatusListener = UrnetworkContractStatusListener()"),
            "Bridge обязан держать UrnetworkContractStatusListener — иначе contractStatus flow всегда UNKNOWN, " +
                "UrnetworkContractStatusObserver не сможет ловить insufficient balance.",
        )
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        assertTrue(
            startBlock.contains("contractStatusListener.attach("),
            "runStartOnMain обязан вызывать contractStatusListener.attach(device) после device init — " +
                "иначе listener никогда не подпишется и insufficientBalance событие не дойдёт до Observer.",
        )
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        assertTrue(
            stopBlock.contains("contractStatusListener.detach()"),
            "stopUnderLock обязан вызывать contractStatusListener.detach() — иначе listener " +
                "remains attached → memory leak + ghost callbacks после teardown.",
        )
    }

    @Test
    fun `contractStatus override возвращает contractStatusListener_status`() {
        val regex = Regex(
            "override fun contractStatus\\(\\)[^=]*=\\s*contractStatusListener\\.status",
            RegexOption.DOT_MATCHES_ALL,
        )
        assertTrue(
            regex.containsMatchIn(source),
            "contractStatus() обязан возвращать contractStatusListener.status — отдельный StateFlow создаст " +
                "разлив truth: UI читает один flow, listener эмитит в другой, signal теряется.",
        )
    }

    @Test
    fun `connectionStatus listener attached in start and detached in stop`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        assertTrue(
            stateSource.contains("val connectionStatusRef = AtomicReference<String?>"),
            "Bridge must keep ConnectViewController.connectionStatus separately from grid.windowCurrentSize.",
        )
        assertTrue(
            startBlock.contains("attachConnectionStatusListener(cv)"),
            "runStartOnMain must subscribe to addConnectionStatusListener after openConnectViewController.",
        )
        val listenerBlock = locationsSource.substringAfter("fun attachConnectionStatusListener")
            .substringBefore("fun detachConnectionStatusListener")
        assertTrue(
            listenerBlock.contains("bridgeScope.launch(Dispatchers.Main.immediate)"),
            "connectionStatus listener must marshal callback work onto the main thread.",
        )
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        assertTrue(
            stopBlock.contains("detachConnectionStatusListener()"),
            "stopUnderLock must close connectionStatus Sub to prevent callbacks after teardown.",
        )
    }

    @Test
    fun `selectedLocation listener persists SDK chosen country without writing back to DeviceLocal`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        assertTrue(
            stateSource.contains("val selectedLocationSubRef = AtomicReference<Sub?>(null)"),
            "Bridge must keep SelectedLocation Sub so SDK-chosen Best Available country is persisted.",
        )
        assertTrue(
            startBlock.contains("attachSelectedLocationListener(cv)"),
            "runStartOnMain must subscribe to selectedLocation changes after openConnectViewController.",
        )
        val listenerBlock = locationsSource.substringAfter("fun attachSelectedLocationListener")
            .substringBefore("private fun refreshConnectionStatus")
        assertTrue(
            listenerBlock.contains("bridgeScope.launch(Dispatchers.Main.immediate)"),
            "selectedLocation listener must marshal SDK callback work onto the main thread.",
        )
        assertTrue(
            listenerBlock.contains("addSelectedLocationListener") &&
                listenerBlock.contains("refreshSelectedLocation(cv)") &&
                locationsSource.substringAfter("fun refreshSelectedLocation(")
                    .substringBefore("private fun refreshConnectionStatus")
                    .contains("persistObservedConnectLocation(location)"),
            "selectedLocation listener must persist actual SDK location, otherwise settings UI only sees <best>.",
        )
        val observedBlock = locationsSource.substringAfter("private fun persistObservedConnectLocation")
            .substringBefore("private fun persistLocalConnectLocation")
        assertTrue(
            observedBlock.contains("persistLocalConnectLocation(location)") &&
                !observedBlock.contains("device?.connectLocation") &&
                !observedBlock.contains("device?.defaultLocation"),
            "SDK-selected location callback must not write back into DeviceLocal; it can re-enter selectedLocationChanged.",
        )
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        assertTrue(
            stopBlock.contains("detachSelectedLocationListener()"),
            "stopUnderLock must close selectedLocation Sub to prevent callbacks after teardown.",
        )
    }

    @Test
    fun `runtimeSnapshot exposes consumer readiness without relay state`() {
        val body = locationsSource.substringAfter("override fun runtimeSnapshot()")
            .substringBefore("private fun persistConnectLocation")
        assertTrue(
            body.contains("windowStatus") && body.contains("providerStateAdded"),
            "runtimeSnapshot must expose SDK windowStatus.providerStateAdded as consumer readiness signal.",
        )
        assertTrue(
            body.contains("tunnelStarted") && body.contains("connectIssued"),
            "runtimeSnapshot must separate attach/connect readiness from peer count.",
        )
        assertTrue(
            !body.contains("provideMode") && !body.contains("unpaidBytes"),
            "runtimeSnapshot is for URnetwork consumer engine and must not couple to relay payout/provide state.",
        )
    }

    @Test
    fun `cleanupOnFailure closes device without throw sentinel`() {
        val cleanupBlock = source.substringAfter("private suspend fun cleanupOnFailure")
            .substringBefore("private companion object")
        assertTrue(cleanupBlock.contains("deviceRef.getAndSet(null)"))
        assertTrue(cleanupBlock.contains("runCatching"))
    }

    @Test
    fun `runStartOnMain addProvideSecretKeysListener регистрируется до initProvideSecretKeys sentinel`() {
        val runStartBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        assertTrue(runStartBlock.contains("initStartProvideKeys(d, localState, bridgeScope)"))
        val startBlock = source.substringAfter("private fun initStartProvideKeys")
            .substringBefore("private fun applyDeviceFields")
        val listenerIdx = startBlock.indexOf("addProvideSecretKeysListener")
        val initIdx = startBlock.indexOf("d.initProvideSecretKeys()")
        assertTrue(
            listenerIdx >= 0,
            "runStartOnMain обязан вызывать addProvideSecretKeysListener — без listener'а generated keys " +
                "никогда не сохраняются в localState, device становится новым provider identity на каждом рестарте → 0 раздачи.",
        )
        assertTrue(
            listenerIdx < initIdx,
            "addProvideSecretKeysListener обязан регистрироваться ДО d.initProvideSecretKeys() — " +
                "иначе callback может сработать до регистрации listener'а и ключи потеряются.",
        )
    }

    @Test
    fun `runStartOnMain listener сохраняет сгенерированные ключи в localState`() {
        val startBlock = source.substringAfter("private fun initStartProvideKeys")
            .substringBefore("private fun applyDeviceFields")
        val listenerBody = startBlock.substringAfter("addProvideSecretKeysListener {")
            .substringBefore("d.initProvideSecretKeys()")
        assertTrue(
            listenerBody.contains("Dispatchers.Main.immediate + NonCancellable"),
            "provideSecretKeys persistence in runStartOnMain must survive normal stop/switch cancellation.",
        )
        assertTrue(
            listenerBody.contains("localState.provideSecretKeys = "),
            "Listener в runStartOnMain обязан сохранять ключи через localState.provideSecretKeys — " +
                "без этого provider identity сбрасывается на каждом рестарте → 0 раздачи.",
        )
    }

    @Test
    fun `ensureDeviceOnMain addProvideSecretKeysListener регистрируется до initProvideSecretKeys sentinel`() {
        val ensureBlock = source.substringAfter("private suspend fun ensureDeviceOnMain")
            .substringBefore("override fun applyPerformanceProfile")
        val listenerIdx = ensureBlock.indexOf("addProvideSecretKeysListener")
        val initIdx = ensureBlock.indexOf("device.initProvideSecretKeys()")
        assertTrue(
            listenerIdx >= 0,
            "ensureDeviceOnMain обязан вызывать addProvideSecretKeysListener — " +
                "этот path используется для location browse без full engine start (settings screen).",
        )
        assertTrue(
            listenerIdx < initIdx,
            "addProvideSecretKeysListener обязан регистрироваться ДО device.initProvideSecretKeys().",
        )
        val listenerBody = ensureBlock.substringAfter("addProvideSecretKeysListener {")
            .substringBefore("device.initProvideSecretKeys()")
        assertTrue(
            listenerBody.contains("Dispatchers.Main.immediate + NonCancellable"),
            "provideSecretKeys persistence in ensureDeviceOnMain must survive normal stop/switch cancellation.",
        )
    }

    @Test
    fun `provideSecretKeys listener вызывает sub close после сохранения — one-shot listener`() {
        val startBlock = source.substringAfter("private fun initStartProvideKeys")
            .substringBefore("private fun applyDeviceFields")
        val listenerBody = startBlock.substringAfter("addProvideSecretKeysListener {")
            .substringBefore("d.initProvideSecretKeys()")
        assertTrue(
            listenerBody.contains("sub?.close()"),
            "Listener обязан закрывать Sub после первого вызова — иначе listener остаётся attached " +
                "и может перезаписывать localState.provideSecretKeys при будущих regeneration.",
        )
    }
}
