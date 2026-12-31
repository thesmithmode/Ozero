package ru.ozero.corebackup

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.auth.InMemoryUrnetworkDeviceIdentity
import ru.ozero.enginewarp.AwgParams
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore

internal class AppBackupManagerFixture {
    val ozeroDs = FakePreferencesDataStore()
    val warpStore = FakeWarpSlotStore()
    val urnStore = FakeUrnetworkStore()
    val fptnStore = FakeFptnStore()
    val splitDao = FakeSplitRuleDao()
    val urnIdentity = InMemoryUrnetworkDeviceIdentity(ByteArray(32) { (it + 1).toByte() })

    val manager = AppBackupManager(
        ozeroDs,
        warpStore,
        urnStore,
        splitDao,
        fptnStore,
        urnetworkDeviceIdentity = urnIdentity,
    )

    val sampleWarpSlot = WarpConfigSlot(
        id = "warp-id-1",
        name = "Main",
        isActive = true,
        config = WarpConfig(
            privateKey = "privKey",
            publicKey = "pubKey",
            peerPublicKey = "peerPub",
            peerEndpoint = "engage.cloudflareclient.com:2408",
            interfaceAddressV4 = "172.16.0.2/32",
            interfaceAddressV6 = "2606::1/128",
            accountLicense = "lic",
            mtu = 1280,
            dnsServers = listOf("1.1.1.1"),
            keepaliveSeconds = 25,
            awgParams = AwgParams(
                junkPacketCount = 5,
                junkPacketMinSize = 100,
                junkPacketMaxSize = 200,
                initPacketJunkSize = 0,
                responsePacketJunkSize = 0,
                initPacketMagicHeader = 1L,
                responsePacketMagicHeader = 2L,
                cookieReplyMagicHeader = 3L,
                transportMagicHeader = 4L,
            ),
        ),
    )

    fun makeMinimalBackup() = AppBackupData(
        exportedAt = "2026-05-05T00:00:00Z",
        settings = BackupSettings(
            splitMode = null, ipv6Enabled = null, autoStart = null,
            manualEngine = null, bydpiWinningArgs = null, urnetworkEnabled = null,
            urnetworkJwt = null, customDnsServers = null, hostsMode = null,
            hostsList = null, uiLocaleTag = null, appMode = null,
            fptnToken = null,
        ),
        urnetwork = BackupUrnetwork(),
        warpSlots = emptyList(),
        splitRules = emptyList(),
    )

    class FakePreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> get() = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    class FakeWarpSlotStore : WarpConfigSlotStore {
        val slots = MutableStateFlow<List<WarpConfigSlot>>(emptyList())
        override fun slots(): Flow<List<WarpConfigSlot>> = slots
        override fun activeSlot(): Flow<WarpConfigSlot?> = slots.map { it.firstOrNull { s -> s.isActive } }
        override fun activeConfig(): Flow<WarpConfig?> = slots.map { it.firstOrNull { s -> s.isActive }?.config }
        override suspend fun addSlot(
            name: String,
            config: WarpConfig,
            rawIni: String?,
            endpointList: List<String>,
        ): String = error("not used")
        override suspend fun setActive(id: String) = Unit
        override suspend fun rename(id: String, name: String) = Unit
        override suspend fun updateSlot(
            id: String,
            name: String,
            config: WarpConfig,
            rawIni: String?,
            endpointList: List<String>,
        ) = Unit
        override suspend fun delete(id: String) = Unit
        override suspend fun clear() {
            slots.value = emptyList()
        }
        override suspend fun replaceAll(newSlots: List<WarpConfigSlot>) {
            slots.value = newSlots
        }
    }

    class FakeUrnetworkStore : UrnetworkConfigStore {
        private val delegate = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore()
        fun inject(transform: (ru.ozero.engineurnetwork.UrnetworkConfig) -> ru.ozero.engineurnetwork.UrnetworkConfig) {
            delegate.inject(transform)
        }
        override fun config() = delegate.config()
        override suspend fun update(
            transform: (ru.ozero.engineurnetwork.UrnetworkConfig) -> ru.ozero.engineurnetwork.UrnetworkConfig,
        ) = delegate.update(transform)
    }

    class FakeSplitRuleDao : AppSplitRuleDao {
        val rules = MutableStateFlow<List<AppSplitRule>>(emptyList())
        var failReplacement = false
        override suspend fun upsert(rule: AppSplitRule) {
            val current = rules.value.toMutableList()
            current.removeAll { it.packageName == rule.packageName }
            current.add(rule)
            rules.value = current
        }
        override fun observeAll(): Flow<List<AppSplitRule>> = rules
        override suspend fun getForMode(isExcluded: Boolean) = rules.value.filter { it.isExcluded == isExcluded }
        override suspend fun delete(packageName: String) {
            rules.value = rules.value.filter { it.packageName != packageName }
        }

        override suspend fun deleteForModeAndPackages(isExcluded: Boolean, packageNames: List<String>) {
            rules.value = rules.value.filterNot { it.isExcluded == isExcluded && it.packageName in packageNames }
        }

        override suspend fun deleteAll() {
            rules.value = emptyList()
        }

        override suspend fun replaceAll(rules: List<AppSplitRule>) {
            check(!failReplacement)
            this.rules.value = rules.associateBy { it.packageName }.values.toList()
        }
    }

    class FakeFptnStore : FptnConfigStore {
        private val delegate = ru.ozero.enginefptn.InMemoryFptnConfigStore()
        fun inject(transform: (FptnConfig) -> FptnConfig) = delegate.inject(transform)
        override fun config() = delegate.config()
        override fun currentConfig(): FptnConfig = delegate.currentConfig()
        override suspend fun update(transform: (FptnConfig) -> FptnConfig) = delegate.update(transform)
    }

    class FakeStrategyBackupProvider : StrategyBackupProvider {
        var exported: BackupStrategy = BackupStrategy()
        var imported: BackupStrategy? = null
        override suspend fun export(): BackupStrategy = exported
        override suspend fun importWithCommit(strategy: BackupStrategy, commit: suspend () -> Unit) {
            val previous = imported
            imported = strategy
            var committed = false
            try {
                commit()
                committed = true
            } finally {
                if (!committed) imported = previous
            }
        }
    }
}
