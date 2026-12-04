package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.ImportedWarpConfig
import ru.ozero.enginewarp.RegisteredWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpFileImporter
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineActiveSelectionRaceTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: SelectionRaceStore
    private lateinit var importer: SelectionRaceImporter
    private lateinit var viewModel: WarpEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = SelectionRaceStore()
        importer = SelectionRaceImporter()
        viewModel = WarpEngineSettingsViewModel(store, NoOpAutoConfig, importer)
        viewModel.ioDispatcher = dispatcher
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `late rollback from failed selection cannot replace a later successful selection`() = runTest {
        val idA = store.add("A", CONFIG)
        val idB = store.add("B", CONFIG.copy(privateKey = "private-b"))
        val idC = store.add("C", CONFIG.copy(privateKey = "private-c"))
        advanceUntilIdle()
        val recoveryStarted = CompletableDeferred<List<WarpConfigSlot>>()
        val finishRecovery = CompletableDeferred<Unit>()
        store.beforeSetActive = { id ->
            if (id == idB) throw IOException("B write failed")
        }
        store.beforeNextSlotsEmission = { snapshot ->
            recoveryStarted.complete(snapshot)
            finishRecovery.await()
        }

        viewModel.onSetActive(idB)
        assertEquals(idB, viewModel.uiState.value.activeSlotId)
        runCurrent()
        assertEquals(idA, recoveryStarted.await().first { it.isActive }.id)

        viewModel.onSetActive(idC)
        assertEquals(idC, viewModel.uiState.value.activeSlotId)
        runCurrent()
        assertEquals(idA, store.slots().first().first { it.isActive }.id)

        finishRecovery.complete(Unit)
        advanceUntilIdle()

        assertEquals(idC, store.slots().first().first { it.isActive }.id)
        assertEquals(idC, viewModel.uiState.value.activeSlotId)
        assertNull(viewModel.uiState.value.errorMessageRes)
    }

    @Test
    fun `selection completion cannot restore a deleted slot list`() = runTest {
        val idA = store.add("A", CONFIG)
        val idB = store.add("B", CONFIG.copy(privateKey = "private-b"))
        val idC = store.add("C", CONFIG.copy(privateKey = "private-c"))
        advanceUntilIdle()
        val snapshotTaken = CompletableDeferred<List<WarpConfigSlot>>()
        val finishSnapshot = CompletableDeferred<Unit>()
        store.beforeNextSlotsEmission = { snapshot ->
            snapshotTaken.complete(snapshot)
            finishSnapshot.await()
        }

        viewModel.onSetActive(idB)
        assertEquals(idB, viewModel.uiState.value.activeSlotId)
        runCurrent()
        assertEquals(idB, snapshotTaken.await().first { it.isActive }.id)

        viewModel.onDeleteSlot(idC)
        runCurrent()
        assertEquals(idB, viewModel.uiState.value.activeSlotId)
        assertEquals(setOf(idA, idB, idC), store.slots().first().map { it.id }.toSet())

        finishSnapshot.complete(Unit)
        advanceUntilIdle()

        assertUiMatchesStore(expectedActiveId = idB)
        assertEquals(setOf(idA, idB), viewModel.uiState.value.slots.map { it.id }.toSet())
    }

    @Test
    fun `selection completion cannot restore a list from before import`() = runTest {
        val idA = store.add("A", CONFIG)
        val idB = store.add("B", CONFIG.copy(privateKey = "private-b"))
        advanceUntilIdle()
        val snapshotTaken = CompletableDeferred<List<WarpConfigSlot>>()
        val finishSnapshot = CompletableDeferred<Unit>()
        store.beforeNextSlotsEmission = { snapshot ->
            snapshotTaken.complete(snapshot)
            finishSnapshot.await()
        }
        importer.result = Result.success(
            ImportedWarpConfig(CONFIG.copy(privateKey = "private-imported"), rawIni = "[Interface]"),
        )

        viewModel.onSetActive(idB)
        assertEquals(idB, viewModel.uiState.value.activeSlotId)
        runCurrent()
        assertEquals(idB, snapshotTaken.await().first { it.isActive }.id)

        viewModel.onImportFile(ByteArrayInputStream(byteArrayOf()), "Imported.conf")
        runCurrent()
        assertEquals(idB, viewModel.uiState.value.activeSlotId)
        assertEquals(setOf(idA, idB), store.slots().first().map { it.id }.toSet())

        finishSnapshot.complete(Unit)
        advanceUntilIdle()

        val imported = store.slots().first().first { it.name == "Imported.conf" }
        assertUiMatchesStore(expectedActiveId = imported.id)
        assertEquals(setOf(idA, idB, imported.id), viewModel.uiState.value.slots.map { it.id }.toSet())
    }

    private suspend fun assertUiMatchesStore(expectedActiveId: String) {
        val storedSlots = store.slots().first()
        assertEquals(storedSlots, viewModel.uiState.value.slots)
        assertEquals(expectedActiveId, storedSlots.first { it.isActive }.id)
        assertEquals(expectedActiveId, viewModel.uiState.value.activeSlotId)
    }

    private class SelectionRaceStore : WarpConfigSlotStore {
        private val slotFlow = MutableStateFlow<List<WarpConfigSlot>>(emptyList())
        var beforeSetActive: suspend (String) -> Unit = {}
        var beforeNextSlotsEmission: (suspend (List<WarpConfigSlot>) -> Unit)? = null

        suspend fun add(name: String, config: WarpConfig): String {
            val id = "slot-${slotFlow.value.size}"
            val isActive = slotFlow.value.none { it.isActive }
            slotFlow.value = slotFlow.value + WarpConfigSlot(id = id, name = name, config = config, isActive = isActive)
            return id
        }

        override fun slots(): Flow<List<WarpConfigSlot>> {
            val hook = beforeNextSlotsEmission.also { beforeNextSlotsEmission = null }
            return flow {
                val snapshot = slotFlow.value
                hook?.invoke(snapshot)
                emit(snapshot)
                emitAll(slotFlow)
            }
        }

        override fun activeSlot() = slotFlow.map { slots -> slots.firstOrNull { it.isActive } }

        override fun activeConfig() = slotFlow.map { slots -> slots.firstOrNull { it.isActive }?.config }

        override suspend fun setActive(id: String) {
            beforeSetActive(id)
            slotFlow.value = slotFlow.value.map { it.copy(isActive = it.id == id) }
        }

        override suspend fun addSlot(
            name: String,
            config: WarpConfig,
            rawIni: String?,
            endpointList: List<String>,
        ) = add(name, config)

        override suspend fun rename(id: String, name: String) {
            slotFlow.value = slotFlow.value.map { if (it.id == id) it.copy(name = name) else it }
        }

        override suspend fun updateSlot(
            id: String,
            name: String,
            config: WarpConfig,
            rawIni: String?,
            endpointList: List<String>,
        ) {
            slotFlow.value = slotFlow.value.map {
                if (it.id == id) it.copy(name = name, config = config) else it
            }
        }

        override suspend fun delete(id: String) {
            slotFlow.value = slotFlow.value.filterNot { it.id == id }
        }

        override suspend fun clear() {
            slotFlow.value = emptyList()
        }

        override suspend fun replaceAll(slots: List<WarpConfigSlot>) {
            slotFlow.value = slots
        }
    }

    private object NoOpAutoConfig : WarpAutoConfig {
        override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> =
            Result.failure(UnsupportedOperationException())
    }

    private class SelectionRaceImporter : WarpFileImporter {
        var result: Result<ImportedWarpConfig> = Result.failure(UnsupportedOperationException())

        override fun import(stream: InputStream): Result<ImportedWarpConfig> = result
    }

    private companion object {
        val CONFIG = WarpConfig(
            privateKey = "private-a",
            peerPublicKey = "peer-key",
            peerEndpoint = "warp.example:2408",
            interfaceAddressV4 = "172.16.0.2/32",
            interfaceAddressV6 = "2606:4700:110:8a4c::2/128",
        )
    }
}
