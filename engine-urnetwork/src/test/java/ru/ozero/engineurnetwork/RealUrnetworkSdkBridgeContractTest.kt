package ru.ozero.engineurnetwork

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RealUrnetworkSdkBridgeContractTest {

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
        File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkBridgeLocations.kt",
        ).readText()
    }

    @Test
    fun `start() guard already running возвращает Success — идемпотентен для RelayCoordinator`() {
        val guardBlock = source.substringAfter("if (running.get())").substringBefore("startJobRef.set")
        assertTrue(
            source.contains("running.get()"),
            "start() обязан проверять running.get() при двойном вызове",
        )
        assertTrue(
            guardBlock.contains("StartResult.Success"),
            "start() при already running обязан возвращать Success (идемпотентность для RelayCoordinator) — " +
                "возврат Failed блокирует relay когда URnetwork-движок уже запущен bridge.",
        )
        assertTrue(
            !guardBlock.contains("StartResult.Failed"),
            "start() при already running НЕ должен возвращать Failed — relay coordinator не сможет запустить relay.",
        )
    }

    @Test
    fun `stop() сбрасывает running и cancel'ит in-flight start ДО lifecycleMutex withLock`() {
        val stopBlock = source.substringAfter("override suspend fun stop() {")
            .substringBefore("private suspend fun stopUnderLock")
        val runningSetFalseIdx = stopBlock.indexOf("running.set(false)")
        val startCancelIdx = stopBlock.indexOf("startJobRef.getAndSet(null)")
        val withLockIdx = stopBlock.indexOf("lifecycleMutex.withLock")
        assertTrue(
            runningSetFalseIdx in 0 until withLockIdx,
            "running.set(false) обязан быть ДО lifecycleMutex.withLock — иначе stop ждёт мьютекс " +
                "за 30s start init, а JNI gates остаются открытыми.",
        )
        assertTrue(
            startCancelIdx in 0 until withLockIdx,
            "startJobRef.getAndSet(null) с cancel обязан быть ДО lifecycleMutex.withLock — иначе " +
                "stop тщетно ждёт mutex который держит in-flight start. Симптом: 'already running' " +
                "на следующий start после неудачной попытки переключения движка.",
        )
    }

    @Test
    fun `start() регистрирует свой Job в startJobRef для stop()-cancel`() {
        val startBlock = source.substringAfter("override suspend fun start(")
            .substringBefore("private suspend fun runStartOnMain")
        assertTrue(
            startBlock.contains("startJobRef.set"),
            "start() обязан зарегистрировать свой Job в startJobRef — иначе stop() не сможет " +
                "cancel'ить in-flight init для освобождения lifecycleMutex.",
        )
        assertTrue(
            startBlock.contains("startJobRef.compareAndSet"),
            "start() обязан очищать startJobRef в finally — иначе stale Job-ref после успешного start.",
        )
    }

    @Test
    fun `start() требует non-blank byClientJwt`() {
        assertTrue(source.contains("byClientJwt.isBlank()") && source.contains("byClientJwt is blank"))
    }

    @Test
    fun `start() и attachTun выполняются на Main thread`() {
        assertTrue(
            source.contains("Dispatchers.Main.immediate"),
            "Go runtime + non-locked OSThread = SIGABRT на Nubia/RedMagic",
        )
    }

    @Test
    fun `applyDeviceFields helper применяет 13 device-полей — единый источник правды`() {
        val block = source.substringAfter("private fun applyDeviceFields(")
            .substringBefore("private const val TAG")
        val requiredFields = listOf(
            "providePaused",
            "routeLocal",
            "provideMode",
            "connectLocation",
            "defaultLocation",
            "canShowRatingDialog",
            "provideControlMode",
            "vpnInterfaceWhileOffline",
            "canRefer",
            "allowForeground",
            "provideNetworkMode",
            "canPromptIntroFunnel",
            "performanceProfile",
        )
        requiredFields.forEach { field ->
            assertTrue(
                block.contains("device.$field ="),
                "applyDeviceFields обязан выставлять device.$field — " +
                    "паритет с upstream DeviceManager.kt:132-144. Без этого SDK возвращает только " +
                    "страны без городов/регионов в LocationsViewController.",
            )
        }
    }

    @Test
    fun `applyDeviceFields делает default best available явным connectLocation`() {
        val block = source.substringAfter("private fun applyDeviceFields(")
            .substringBefore("private const val TAG")
        assertTrue(
            block.contains("bestAvailableConnectLocation()"),
            "applyDeviceFields не должен оставлять device.connectLocation null для default Best Available — " +
                "иначе SDK стартует без выбранной connect location до ручного клика.",
        )
        assertTrue(
            locationsSource.contains("ConnectLocationId") && locationsSource.contains("id.bestAvailable = true"),
            "Best Available должен передаваться в SDK как ConnectLocationId.bestAvailable=true.",
        )
    }

    @Test
    fun `runStartOnMain и ensureDeviceOnMain делегируют в applyDeviceFields — single source of truth`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        val ensureBlock = source.substringAfter("private suspend fun ensureDeviceOnMain")
            .substringBefore("override fun applyPerformanceProfile")
        assertTrue(
            startBlock.contains("applyDeviceFields(d, localState, DeviceInitMode.FULL_START)"),
            "runStartOnMain обязан делегировать применение 13 device-полей в applyDeviceFields — " +
                "иначе разъезжается с ensureDeviceOnMain (как в v0.1.7) → SDK скрывает regions/cities " +
                "при engine.start без открытия settings.",
        )
        assertTrue(
            ensureBlock.contains("applyDeviceFields(device, localState, DeviceInitMode.LOCATION_BROWSE)"),
            "ensureDeviceOnMain обязан делегировать в applyDeviceFields — " +
                "иначе разъезжается с runStartOnMain.",
        )
    }

    @Test
    fun `runStartOnMain reapplies full start mode when reusing browse-created device`() {
        val reuseBlock = source.substringAfter("if (existingDevice != null)")
            .substringBefore("val space = try")

        assertTrue(reuseBlock.contains("existingDevice.networkSpace?.asyncLocalState?.localState"))
        assertTrue(reuseBlock.contains("applyDeviceFields(existingDevice, localState, DeviceInitMode.FULL_START)"))
        assertTrue(reuseBlock.contains("existingDevice.providePaused = DeviceInitMode.FULL_START.providePaused"))
    }

    @Test
    fun `browse-only init explicitly keeps provide paused`() {
        assertEquals(true, DeviceInitMode.FULL_START.providePaused)
        assertEquals(true, DeviceInitMode.LOCATION_BROWSE.providePaused)
    }

    @Test
    fun `applyDeviceFields мигрирует provider mode до открытия SDK controllers`() {
        val block = source.substringAfter("private fun applyDeviceFields(")
            .substringBefore("private const val TAG")
        assertTrue(
            block.contains("val normalizedControlMode = UrnetworkProvideControlMode.ALWAYS.rawValue"),
            "applyDeviceFields обязан принудительно мигрировать localState.provideControlMode в ALWAYS " +
                "до открытия controllers — старый persisted auto оставляет SDK в non-provider mode.",
        )
        assertTrue(
            block.contains("val effectiveProvideMode = Sdk.ProvideModePublic"),
            "applyDeviceFields обязан принудительно выставлять ProvideModePublic — иначе старый " +
                "localState.provideMode=None переживает DataStore migration.",
        )
        assertTrue(
            block.contains("localState.provideControlMode = normalizedControlMode"),
            "applyDeviceFields обязан сохранять migrated provideControlMode обратно в SDK localState.",
        )
        assertTrue(
            block.contains("localState.provideMode = effectiveProvideMode"),
            "applyDeviceFields обязан сохранять migrated provideMode обратно в SDK localState.",
        )
    }

    @Test
    fun `setProvideControlMode ALWAYS also applies ProvideModePublic`() {
        val block = provideControlSource.substringAfter("fun setProvideControlMode(")
            .substringBefore("fun setProvideNetworkMode")
        assertTrue(
            block.contains("device?.provideMode = Sdk.ProvideModePublic"),
            "Runtime ALWAYS setter обязан менять provideMode, не только provideControlMode.",
        )
        assertTrue(
            block.contains("localState?.provideMode = Sdk.ProvideModePublic"),
            "Runtime ALWAYS setter обязан сохранять provideMode migration в SDK localState.",
        )
    }

    @Test
    fun `applyDeviceFields keeps provide always active and clamps networks to wifi or all`() {
        val bytecode = compiledMethodBytecode("applyDeviceFields", "RealUrnetworkSdkBridgeKt")
        assertTrue(
            bytecode.contains("UrnetworkProvideNetworkMode\$Companion.fromRaw"),
            "applyDeviceFields обязан нормализовать legacy provideNetworkMode в WIFI/ALL, " +
                "чтобы старые значения не отключали provider.",
        )
        assertTrue(
            bytecode.contains("com/bringyour/sdk/LocalState.setProvideNetworkMode"),
            "Нормализованный provideNetworkMode обязан сохраняться в SDK localState.",
        )
        assertTrue(
            bytecode.contains("com/bringyour/sdk/DeviceLocal.setProvidePaused"),
            "applyDeviceFields не должен отключать раздачу: URnetwork provider всегда активен.",
        )
        assertTrue(
            bytecode.contains("com/bringyour/sdk/DeviceLocal.setProvideNetworkMode"),
            "applyDeviceFields обязан применять нормализованный network scope в SDK device.",
        )
    }

    @Test
    fun `setProvideNetworkMode persists only network scope without pausing provider`() {
        val bytecode = compiledMethodBytecode("setProvideNetworkMode", "UrnetworkProvideControl")
        assertTrue(
            bytecode.contains("com/bringyour/sdk/DeviceLocal.setProvideNetworkMode"),
            "Runtime смена Wi-Fi/Wi-Fi+cellular должна обновлять SDK device.",
        )
        assertTrue(
            bytecode.contains("com/bringyour/sdk/LocalState.setProvideNetworkMode"),
            "Runtime смена Wi-Fi/Wi-Fi+cellular должна сохраняться в SDK localState.",
        )
        assertTrue(
            !bytecode.contains("setProvidePaused"),
            "Смена сети раздачи не должна уметь выключать раздачу полностью.",
        )
    }

    @Test
    fun `setProvideNetworkMode logs missing device instead of success`() {
        val bytecode = compiledClassBytecode(verbose = true, className = "UrnetworkProvideControl")
        assertTrue(
            bytecode.contains("skipped - device=null"),
            "setProvideNetworkMode не должен логировать OK, если deviceRef пустой и обновлять нечего.",
        )
    }

    private fun compiledMethodBytecode(methodName: String, className: String = "RealUrnetworkSdkBridge"): String {
        val output = compiledClassBytecode(className = className)
        val marker = Regex("""(?m)^  .* ${Regex.escape(methodName)}\(""").find(output)
        assertTrue(marker != null, "method $methodName not found in javap output")
        val methodOutput = output.substring(marker.range.first)
        val nextMarker = Regex("""(?m)^  (public|private|protected).*\);""").find(methodOutput, 1)
        return if (nextMarker == null) {
            methodOutput
        } else {
            methodOutput.substring(0, nextMarker.range.first)
        }
    }

    private fun compiledClassBytecode(verbose: Boolean = false, className: String = "RealUrnetworkSdkBridge"): String {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val classDir = File(moduleRoot, "build/tmp/kotlin-classes/debug")
        val args = mutableListOf(
            "javap",
            "-classpath",
            classDir.absolutePath,
            "-c",
            "-p",
        )
        if (verbose) args += "-v"
        args += "ru.ozero.engineurnetwork.$className"
        val process = ProcessBuilder(args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        assertTrue(exit == 0, "javap failed with exit=$exit output=$output")
        return output
    }
}
