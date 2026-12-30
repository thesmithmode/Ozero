package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.enginewarp.ImportedWarpConfig
import ru.ozero.enginewarp.RegisteredWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigDuplicateException
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpFileImporter
import java.io.InputStream

@OptIn(ExperimentalCoroutinesApi::class)
abstract class WarpEngineSettingsTestFixtures {

    private val dispatcher = StandardTestDispatcher()
    protected lateinit var store: FakeWarpStore
    protected lateinit var auto: FakeAutoConfig
    protected lateinit var importer: FakeFileImporter
    protected lateinit var vm: WarpEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = FakeWarpStore()
        auto = FakeAutoConfig()
        importer = FakeFileImporter()
        vm = WarpEngineSettingsViewModel(store, auto, importer)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected open class FakeWarpStore : WarpConfigSlotStore {
        private val slotsFlow = MutableStateFlow<List<WarpConfigSlot>>(emptyList())
        val setActiveCalls = mutableListOf<String>()
        var lastUpdateCall: Triple<String, String, WarpConfig>? = null
        var lastUpdateRawIni: String? = null
        var lastUpdateEndpointList: List<String>? = null
        private var idCounter = 0

        fun slotCount() = slotsFlow.value.size

        override fun slots(): Flow<List<WarpConfigSlot>> = slotsFlow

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

    protected class FakeFileImporter : WarpFileImporter {
        var result: Result<ImportedWarpConfig> = Result.failure(IllegalStateException("not-stubbed"))
        fun setConfig(cfg: WarpConfig, rawIni: String = "[Interface]\n[Peer]\n") {
            result = Result.success(ImportedWarpConfig(cfg, rawIni))
        }
        override fun import(stream: InputStream): Result<ImportedWarpConfig> = result
    }

    protected class FakeAutoConfig : WarpAutoConfig {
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

    protected val sampleConfig = WarpConfig(
        privateKey = "priv",
        publicKey = "pub",
        peerPublicKey = "peer",
        peerEndpoint = "engage.cloudflareclient.com:2408",
        interfaceAddressV4 = "10.0.0.1",
        interfaceAddressV6 = "::/128",
        accountLicense = "LIC",
    )
}
