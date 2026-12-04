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
import java.io.IOException
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineActiveSelectionRaceTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: SelectionRaceStore
    private lateinit var viewModel: WarpEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = SelectionRaceStore()
        viewModel = WarpEngineSettingsViewModel(store, NoOpAutoConfig, NoOpFileImporter)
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
        advanceUntilIdle()
        assertEquals(idC, store.slots().first().first { it.isActive }.id)
        assertEquals(idC, viewModel.uiState.value.activeSlotId)

        finishRecovery.complete(Unit)
        advanceUntilIdle()

        assertEquals(idC, store.slots().first().first { it.isActive }.id)
        assertEquals(idC, viewModel.uiState.value.activeSlotId)
        assertNull(viewModel.uiState.value.errorMessageRes)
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

    private object NoOpFileImporter : WarpFileImporter {
        override fun import(stream: InputStream): Result<ImportedWarpConfig> =
            Result.failure(UnsupportedOperationException())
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
