package ru.ozero.enginewarp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.IpProbeRoute
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.Upstream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

internal val warpContractSampleConfig = WarpConfig(
    privateKey = "p",
    publicKey = "P",
    peerPublicKey = "PP",
    peerEndpoint = "162.159.192.1:2408",
    interfaceAddressV4 = "172.16.0.2/32",
    interfaceAddressV6 = "2606:4700::1/128",
    accountLicense = "L",
)

internal fun warpContractEngine(
    activeConfig: WarpConfig? = null,
    activeRawIni: String? = null,
    autoConfigResult: Result<RegisteredWarpConfig> = Result.success(
        RegisteredWarpConfig(warpContractSampleConfig, "[Interface]\n[Peer]\n"),
    ),
    bridge: FakeWarpSdkBridge = FakeWarpSdkBridge(),
    uapiPath: String = "/data/data/ru.ozero.app",
    ipv6Enabled: Boolean = true,
    handshakeChecker: (String, String) -> Boolean = { _, _ -> true },
    warpReadyTimeoutMs: Long = 500L,
    warpReadyPollMs: Long = 50L,
): Triple<EngineWarp, FakeWarpAutoConfig, FakeWarpConfigSlotStore> {
    val store = FakeWarpConfigSlotStore(activeConfig = activeConfig, activeRawIni = activeRawIni)
    val auto = FakeWarpAutoConfig(autoConfigResult)
    val e = EngineWarp(
        autoConfig = auto,
        configStore = store,
        sdkBridge = bridge,
        uapiPathProvider = { uapiPath },
        socketProtector = ru.ozero.enginescore.VpnSocketProtector { true },
        ipv6EnabledProvider = { ipv6Enabled },
        handshakeChecker = handshakeChecker,
        warpReadyTimeoutMs = warpReadyTimeoutMs,
        warpReadyPollMs = warpReadyPollMs,
    )
    return Triple(e, auto, store)
}

internal fun warpContractEngineIpv6(
    ipv6Enabled: Boolean,
    activeConfig: WarpConfig = warpContractSampleConfig,
    activeRawIni: String? = null,
    bridge: FakeWarpSdkBridge = FakeWarpSdkBridge(),
): Triple<EngineWarp, FakeWarpAutoConfig, FakeWarpConfigSlotStore> {
    val store = FakeWarpConfigSlotStore(activeConfig = activeConfig, activeRawIni = activeRawIni)
    val auto = FakeWarpAutoConfig(
        Result.success(RegisteredWarpConfig(activeConfig, activeRawIni ?: "")),
    )
    val e = EngineWarp(
        autoConfig = auto,
        configStore = store,
        sdkBridge = bridge,
        uapiPathProvider = { "/tmp" },
        socketProtector = ru.ozero.enginescore.VpnSocketProtector { true },
        ipv6EnabledProvider = { ipv6Enabled },
        handshakeChecker = { _, _ -> true },
    )
    return Triple(e, auto, store)
}

internal class FakeWarpAutoConfig(
    private val result: Result<RegisteredWarpConfig>,
) : WarpAutoConfig {
    var registerCalls: Int = 0
    override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> {
        registerCalls++
        return result
    }
}

data class AddedSlot(val name: String, val config: WarpConfig, val rawIni: String?)

internal class FakeWarpConfigSlotStore(
    activeConfig: WarpConfig?,
    activeRawIni: String? = null,
) : WarpConfigSlotStore {
    private val activeFlow = MutableStateFlow(activeConfig)
    private val slotsList = MutableStateFlow<List<WarpConfigSlot>>(emptyList())
    var lastAdded: AddedSlot? = null
        private set

    init {
        if (activeConfig != null) {
            slotsList.value = listOf(
                WarpConfigSlot(
                    id = "init",
                    name = "Init",
                    config = activeConfig,
                    isActive = true,
                    rawIniOverride = activeRawIni,
                ),
            )
        }
    }

    override fun slots(): Flow<List<WarpConfigSlot>> = slotsList
    override fun activeSlot(): Flow<WarpConfigSlot?> = MutableStateFlow(slotsList.value.firstOrNull { it.isActive })
    override fun activeConfig(): Flow<WarpConfig?> = activeFlow

    override suspend fun addSlot(
        name: String,
        config: WarpConfig,
        rawIni: String?,
        endpointList: List<String>,
    ): String {
        lastAdded = AddedSlot(name, config, rawIni)
        val id = "fake-${slotsList.value.size}"
        slotsList.value = slotsList.value +
            WarpConfigSlot(
                id = id,
                name = name,
                config = config,
                isActive = slotsList.value.isEmpty(),
                rawIniOverride = rawIni,
                endpointList = endpointList,
            )
        activeFlow.value = config
        return id
    }

    override suspend fun setActive(id: String) {
        slotsList.value = slotsList.value.map { it.copy(isActive = it.id == id) }
        activeFlow.value = slotsList.value.firstOrNull { it.id == id }?.config
    }

    override suspend fun rename(id: String, name: String) {
        slotsList.value = slotsList.value.map { if (it.id == id) it.copy(name = name) else it }
    }

    override suspend fun updateSlot(
        id: String,
        name: String,
        config: WarpConfig,
        rawIni: String?,
        endpointList: List<String>,
    ) {
        slotsList.value = slotsList.value.map {
            if (it.id == id) {
                it.copy(name = name, config = config, rawIniOverride = rawIni, endpointList = endpointList)
            } else {
                it
            }
        }
    }

    override suspend fun delete(id: String) {
        slotsList.value = slotsList.value.filter { it.id != id }
    }

    override suspend fun clear() {
        slotsList.value = emptyList()
        activeFlow.value = null
    }

    override suspend fun replaceAll(slots: List<WarpConfigSlot>) {
        slotsList.value = slots
        activeFlow.value = slots.firstOrNull { it.isActive }?.config
    }
}
