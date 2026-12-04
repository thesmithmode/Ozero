package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.R
import ru.ozero.enginewarp.ImportedWarpConfig
import ru.ozero.enginewarp.RegisteredWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigDuplicateException
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpFileImporter
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineSettingsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: FakeWarpStore
    private lateinit var auto: FakeAutoConfig
    private lateinit var importer: FakeFileImporter
    private lateinit var vm: WarpEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = FakeWarpStore()
        auto = FakeAutoConfig()
        importer = FakeFileImporter()
        vm = WarpEngineSettingsViewModel(store, auto, importer)
        vm.ioDispatcher = dispatcher
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `init подхватывает слоты из store`() = runTest {
        store.addSlot("Test", SAMPLE)
        val freshVm = WarpEngineSettingsViewModel(store, FakeAutoConfig(), FakeFileImporter())
        advanceUntilIdle()
        assertEquals(1, freshVm.uiState.value.slots.size)
        assertEquals("Test", freshVm.uiState.value.slots[0].name)
    }

    @Test
    fun `init с пустым store — НЕ запускает register без действия пользователя`() = runTest {
        auto.setConfig(SAMPLE)
        advanceUntilIdle()
        assertEquals(0, auto.callCount, "Пустой store не должен запускать register без клика")
        assertTrue(vm.uiState.value.slots.isEmpty())
    }

    @Test
    fun `init с непустым store — НЕ запускает register`() = runTest {
        store.addSlot("Existing", SAMPLE)
        val freshAuto = FakeAutoConfig()
        val freshVm = WarpEngineSettingsViewModel(store, freshAuto, FakeFileImporter())
        advanceUntilIdle()
        assertEquals(0, freshAuto.callCount, "Непустой store не должен запускать register")
        assertEquals(1, freshVm.uiState.value.slots.size)
    }

    @Test
    fun `migration fail — register НЕ запускается`() = runTest {
        val throwingStore = object : FakeWarpStore() {
            override suspend fun migrateIfNeeded() = error("migration boom")
        }
        val freshAuto = FakeAutoConfig()
        val freshVm = WarpEngineSettingsViewModel(
            throwingStore, freshAuto, FakeFileImporter(),
        )
        advanceUntilIdle()
        assertEquals(0, freshAuto.callCount, "Migration fail не должен запускать register")
        assertEquals("migration boom", freshVm.uiState.value.errorMessage)
    }

    @Test
    fun `activeSlotId обновляется когда слот становится активным`() = runTest {
        val id = store.addSlot("Slot1", SAMPLE)
        advanceUntilIdle()
        assertEquals(id, vm.uiState.value.activeSlotId)
    }

    @Test
    fun `onGenerate success добавляет ровно один слот`() = runTest {
        auto.setConfig(SAMPLE)
        vm.onGenerate()
        advanceUntilIdle()
        assertEquals(1, store.slotCount())
    }

    @Test
    fun `onGenerate failure ставит errorMessageRes-hint и не добавляет слот`() = runTest {
        auto.result = Result.failure<RegisteredWarpConfig>(IllegalStateException("network down"))
        vm.onGenerate()
        advanceUntilIdle()
        val s = vm.uiState.value
        assertFalse(s.isRegistering)
        assertNull(s.errorMessage)
        assertEquals(ru.ozero.app.R.string.warp_register_error_hint, s.errorMessageRes)
        assertEquals(0, store.slotCount())
    }

    @Test
    fun `onGenerate failure без message — тоже errorMessageRes-hint`() = runTest {
        auto.result = Result.failure<RegisteredWarpConfig>(RuntimeException())
        vm.onGenerate()
        advanceUntilIdle()
        assertNull(vm.uiState.value.errorMessage)
        assertEquals(ru.ozero.app.R.string.warp_register_error_hint, vm.uiState.value.errorMessageRes)
    }

    @Test
    fun `onGenerate во время isRegistering=true игнорируется`() = runTest {
        auto.setConfig(SAMPLE)
        auto.callCount = 0
        vm.onGenerate()
        vm.onGenerate()
        vm.onGenerate()
        advanceUntilIdle()
        assertEquals(1, auto.callCount, "Параллельный onGenerate обязан игнорировать дубли")
    }

    @Test
    fun `onGenerate ставит isRegistering=true до завершения`() = runTest {
        var observed = false
        auto.beforeReturn = {
            observed = vm.uiState.value.isRegistering
        }
        auto.setConfig(SAMPLE)
        vm.onGenerate()
        advanceUntilIdle()
        assertTrue(observed, "isRegistering обязан быть true пока auto.register выполняется")
    }

    @Test
    fun `onCancelGenerate отменяет register и сбрасывает isRegistering`() = runTest {
        auto.delayMs = 60_000L
        auto.setConfig(SAMPLE)
        vm.onGenerate()
        runCurrent()
        assertTrue(vm.uiState.value.isRegistering)
        vm.onCancelGenerate()
        runCurrent()
        assertFalse(vm.uiState.value.isRegistering)
        advanceTimeBy(120_000L)
        advanceUntilIdle()
        assertEquals(0, store.slotCount(), "cancel прерывает register — слот не добавляется")
    }

    @Test
    fun `slots обновляется в реальном времени через store`() = runTest {
        advanceUntilIdle()
        assertEquals(0, vm.uiState.value.slots.size)
        store.addSlot("A", SAMPLE)
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.slots.size)
    }

    @Test
    fun `onImportFile success добавляет слот и увеличивает importSuccessCount`() = runTest {
        importer.setConfig(SAMPLE)
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)))
        vm.uiState.first { it.importSuccessCount == 1 }
        assertEquals(1, store.slotCount())
        assertNull(vm.uiState.value.errorMessage)
        assertEquals(1, vm.uiState.value.importSuccessCount)
    }

    @Test
    fun `onImportFile success uses exact display name`() = runTest {
        importer.setConfig(SAMPLE)
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)), "WARPv2_83.conf")
        vm.uiState.first { it.importSuccessCount == 1 }
        assertEquals("WARPv2_83.conf", vm.uiState.value.slots.first().name)
    }

    @Test
    fun `onImportFile blank display name falls back to generated slot names`() = runTest {
        importer.setConfig(SAMPLE)
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)), " ")
        vm.uiState.first { it.importSuccessCount == 1 }
        importer.setConfig(SAMPLE.copy(privateKey = "second-private-key"))
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)), null)
        vm.uiState.first { it.importSuccessCount == 2 }
        val names = vm.uiState.value.slots.map { it.name }.sorted()
        assertEquals(listOf("Ozero-1", "Ozero-2"), names)
    }

    @Test
    fun `onImportFile failure ставит errorMessage и не добавляет слот`() = runTest {
        importer.result = Result.failure<ImportedWarpConfig>(IOException("bad file"))
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)))
        vm.uiState.first { it.errorMessage == "bad file" }
        assertEquals("bad file", vm.uiState.value.errorMessage)
        assertEquals(0, store.slotCount())
    }

    @Test
    fun `onImportFile failure без message — fallback import failed`() = runTest {
        importer.result = Result.failure<ImportedWarpConfig>(RuntimeException())
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)))
        vm.uiState.first { it.errorMessage == "import failed" }
        assertEquals("import failed", vm.uiState.value.errorMessage)
    }

    @Test
    fun `onImportFile успешный дважды разными конфигами — importSuccessCount равен двум`() = runTest {
        importer.setConfig(SAMPLE)
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)))
        vm.uiState.first { it.importSuccessCount == 1 }
        importer.setConfig(SAMPLE.copy(privateKey = "second-private-key"))
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)))
        vm.uiState.first { it.importSuccessCount == 2 }
        assertEquals(2, vm.uiState.value.importSuccessCount)
    }

    @Test
    fun `onImportFile дубликата возвращает errorMessageRes warp_duplicate_hint`() = runTest {
        importer.setConfig(SAMPLE)
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)))
        vm.uiState.first { it.importSuccessCount == 1 }
        vm.onImportFile(ByteArrayInputStream(ByteArray(0)))
        vm.uiState.first { it.errorMessageRes == R.string.warp_duplicate_hint }
        assertEquals(1, store.slotCount(), "дубликат не должен добавляться")
        assertEquals(1, vm.uiState.value.importSuccessCount)
        assertEquals(R.string.warp_duplicate_hint, vm.uiState.value.errorMessageRes)
        assertNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `onSetActive делегирует в store`() = runTest {
        val id1 = store.addSlot("A", SAMPLE)
        val id2 = store.addSlot("B", SAMPLE.copy(privateKey = "p2"))
        advanceUntilIdle()
        assertEquals(id1, vm.uiState.value.activeSlotId)
        vm.onSetActive(id2)
        assertEquals(id2, vm.uiState.value.activeSlotId)
        advanceUntilIdle()
        assertEquals(id2, vm.uiState.value.activeSlotId)
        assertEquals(id2, store.setActiveCalls.lastOrNull())
    }

    @Test
    fun `onSetActive immediately updates UI and serializes rapid selections`() = runTest {
        val id1 = store.addSlot("A", SAMPLE)
        val id2 = store.addSlot("B", SAMPLE.copy(privateKey = "p2"))
        advanceUntilIdle()
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val finishSecond = CompletableDeferred<Unit>()
        store.beforeSetActive = { id ->
            when (id) {
                id2 -> {
                    firstStarted.complete(Unit)
                    finishFirst.await()
                }
                id1 -> {
                    secondStarted.complete(Unit)
                    finishSecond.await()
                }
            }
        }

        vm.onSetActive(id2)
        assertEquals(id2, vm.uiState.value.activeSlotId)
        runCurrent()
        firstStarted.await()

        vm.onSetActive(id1)
        assertEquals(id1, vm.uiState.value.activeSlotId)
        finishFirst.complete(Unit)
        runCurrent()
        secondStarted.await()
        assertEquals(id1, vm.uiState.value.activeSlotId)

        finishSecond.complete(Unit)
        advanceUntilIdle()

        assertEquals(id1, store.slots().first().first { it.isActive }.id)
        assertEquals(listOf(id2, id1), store.setActiveCalls)
        assertEquals(id1, vm.uiState.value.activeSlotId)
    }

    @Test
    fun `onSetActive skips stale queued selection requests`() = runTest {
        val id1 = store.addSlot("A", SAMPLE)
        val id2 = store.addSlot("B", SAMPLE.copy(privateKey = "p2"))
        advanceUntilIdle()

        vm.onSetActive(id2)
        vm.onSetActive(id1)
        assertEquals(id1, vm.uiState.value.activeSlotId)
        advanceUntilIdle()

        assertEquals(listOf(id1), store.setActiveCalls)
        assertEquals(id1, store.slots().first().first { it.isActive }.id)
    }

    @Test
    fun `onSetActive restores persisted selection and reports write failure`() = runTest {
        val id1 = store.addSlot("A", SAMPLE)
        val id2 = store.addSlot("B", SAMPLE.copy(privateKey = "p2"))
        advanceUntilIdle()
        store.setActiveFailure = IOException("write failed")

        vm.onSetActive(id2)
        assertEquals(id2, vm.uiState.value.activeSlotId)
        advanceUntilIdle()

        assertEquals(id1, vm.uiState.value.activeSlotId)
        assertEquals(R.string.warp_selection_save_failed, vm.uiState.value.errorMessageRes)
    }

    @Test
    fun `onSetActive treats failed confirmation as success when retry finds selected slot`() = runTest {
        val id1 = store.addSlot("A", SAMPLE)
        val id2 = store.addSlot("B", SAMPLE.copy(privateKey = "p2"))
        advanceUntilIdle()
        store.nextSlotsReadFailure = IOException("confirmation read failed")

        vm.onSetActive(id2)
        assertEquals(id2, vm.uiState.value.activeSlotId)
        advanceUntilIdle()

        assertEquals(1, store.slotsReadFailures)
        assertEquals(id2, store.slots().first().first { it.isActive }.id)
        assertEquals(id2, vm.uiState.value.activeSlotId)
        assertNull(vm.uiState.value.errorMessageRes)
    }

    @Test
    fun `onDeleteSlot делегирует в store`() = runTest {
        val id = store.addSlot("A", SAMPLE)
        advanceUntilIdle()
        vm.onDeleteSlot(id)
        advanceUntilIdle()
        assertEquals(0, store.slotCount())
    }

    @Test
    fun `init — ошибка миграции — errorMessage установлен`() = runTest {
        val throwingStore = object : FakeWarpStore() {
            override suspend fun migrateIfNeeded() = error("migration boom")
        }
        val vm = WarpEngineSettingsViewModel(
            throwingStore, FakeAutoConfig(), FakeFileImporter(),
        )
        advanceUntilIdle()
        assertEquals("migration boom", vm.uiState.value.errorMessage)
    }

    @Test
    fun `onGenerate сбрасывает progressMirror после успеха`() = runTest {
        auto.setConfig(SAMPLE)
        auto.progressToEmit = "3/78"
        vm.onGenerate()
        advanceUntilIdle()
        assertNull(vm.uiState.value.progressMirror, "progressMirror сбрасывается после успеха")
    }

    open class FakeWarpStore : WarpConfigSlotStore {
        private val slotsFlow = MutableStateFlow<List<WarpConfigSlot>>(emptyList())
        val setActiveCalls = mutableListOf<String>()
        var beforeSetActive: suspend (String) -> Unit = {}
        var setActiveFailure: Exception? = null
        var nextSlotsReadFailure: Exception? = null
        var slotsReadFailures = 0
        var lastUpdateCall: Triple<String, String, WarpConfig>? = null
        var lastUpdateRawIni: String? = null
        var lastUpdateEndpointList: List<String>? = null
        var beforeUpdateSlot: suspend () -> Unit = {}
        var updateSlotFailure: Exception? = null
        private var idCounter = 0

        fun slotCount() = slotsFlow.value.size

        override fun slots(): Flow<List<WarpConfigSlot>> = flow {
            nextSlotsReadFailure?.let { failure ->
                nextSlotsReadFailure = null
                slotsReadFailures++
                throw failure
            }
            emitAll(slotsFlow)
        }

        override fun activeSlot() = slotsFlow.map { list -> list.firstOrNull { it.isActive } }

        override fun activeConfig() = slotsFlow.map { list ->
            list.firstOrNull { it.isActive }?.config
        }

        var lastAddedRawIni: String? = null

        override suspend fun addSlot(
            name: String,
            config: WarpConfig,
            rawIni: String?,
            endpointList: List<String>,
        ): String {
            val fingerprint = listOf(config.privateKey, config.peerPublicKey, config.peerEndpoint)
            val duplicate = slotsFlow.value.firstOrNull {
                listOf(it.config.privateKey, it.config.peerPublicKey, it.config.peerEndpoint) == fingerprint
            }
            if (duplicate != null) {
                throw WarpConfigDuplicateException(duplicate.id, duplicate.name)
            }
            val id = "fake-${idCounter++}"
            val makeActive = slotsFlow.value.isEmpty()
            lastAddedRawIni = rawIni
            slotsFlow.value = slotsFlow.value + WarpConfigSlot(
                id = id,
                name = name,
                config = config,
                isActive = makeActive,
                rawIniOverride = rawIni,
                endpointList = endpointList,
            )
            return id
        }

        override suspend fun setActive(id: String) {
            setActiveCalls.add(id)
            beforeSetActive(id)
            setActiveFailure?.let { throw it }
            slotsFlow.value = slotsFlow.value.map { it.copy(isActive = it.id == id) }
        }

        override suspend fun rename(id: String, name: String) {
            slotsFlow.value = slotsFlow.value.map { if (it.id == id) it.copy(name = name) else it }
        }

        override suspend fun updateSlot(
            id: String,
            name: String,
            config: WarpConfig,
            rawIni: String?,
            endpointList: List<String>,
        ) {
            beforeUpdateSlot()
            updateSlotFailure?.let { throw it }
            lastUpdateCall = Triple(id, name, config)
            lastUpdateRawIni = rawIni
            lastUpdateEndpointList = endpointList
            slotsFlow.value = slotsFlow.value.map {
                if (it.id == id) {
                    it.copy(name = name, config = config, rawIniOverride = rawIni, endpointList = endpointList)
                } else {
                    it
                }
            }
        }

        override suspend fun delete(id: String) {
            slotsFlow.value = slotsFlow.value.filter { it.id != id }
        }

        override suspend fun clear() {
            slotsFlow.value = emptyList()
        }

        override suspend fun replaceAll(slots: List<WarpConfigSlot>) {
            slotsFlow.value = slots
        }
    }

    class FakeFileImporter : WarpFileImporter {
        var result: Result<ImportedWarpConfig> = Result.failure(IllegalStateException("not-stubbed"))
        fun setConfig(cfg: WarpConfig, rawIni: String = "[Interface]\n[Peer]\n") {
            result = Result.success(ImportedWarpConfig(cfg, rawIni))
        }
        override fun import(stream: InputStream): Result<ImportedWarpConfig> = result
    }

    class FakeAutoConfig : WarpAutoConfig {
        var result: Result<RegisteredWarpConfig> = Result.failure(IllegalStateException("not-stubbed"))
        var callCount: Int = 0
        var beforeReturn: () -> Unit = {}
        var delayMs: Long = 0L
        var progressToEmit: String? = null
        var cooldownMs: Long = 0L
        fun setConfig(cfg: WarpConfig, rawIni: String = "[Interface]\n[Peer]\n") {
            result = Result.success(RegisteredWarpConfig(cfg, rawIni))
        }
        override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> {
            callCount++
            beforeReturn()
            progressToEmit?.let { onProgress?.invoke(it) }
            if (delayMs > 0) delay(delayMs)
            return result
        }
        override fun remainingCooldownMs(): Long = cooldownMs
    }

    companion object {
        val SAMPLE = WarpConfig(
            privateKey = "priv",
            publicKey = "pub",
            peerPublicKey = "peer",
            peerEndpoint = "engage.cloudflareclient.com:2408",
            interfaceAddressV4 = "10.0.0.1",
            interfaceAddressV6 = "::/128",
            accountLicense = "LIC",
        )
    }
}
