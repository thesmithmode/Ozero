package ru.ozero.corebackup

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.enginemasque.MasqueProfileStore
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.enginewarp.WarpConfigSlotStore
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppBackupManagerCoverageTest {
    @Test
    fun `export filters blank Urnetwork values and absent device identity`() = runTest {
        val dataStore = MemoryPreferencesDataStore()
        val urnetwork = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byJwt = " ",
                byClientJwt = "",
                devicePubkey = "\t",
                deviceNetworkName = " ",
                selectedLocation = UrnetworkLocationSelection(null, null, null),
            ),
        )
        val manager = manager(dataStore, urnetwork)

        val exported = manager.export(setOf(BackupCategory.URNETWORK)).urnetwork

        assertNull(exported.byJwt)
        assertNull(exported.byClientJwt)
        assertNull(exported.devicePubkey)
        assertNull(exported.deviceNetworkName)
        assertNull(exported.deviceSeed)
        assertNull(exported.selectedLocation)
    }

    @Test
    fun `import rejects unsupported Opera values and safely ignores token without FPTN store`() = runTest {
        val dataStore = MemoryPreferencesDataStore()
        dataStore.edit {
            it[SettingsKeys.OPERA_REGION] = "EU"
            it[SettingsKeys.OPERA_SELECTION] = "first"
            it[SettingsKeys.OPERA_SERVER_ADDRESS] = "old.example,192.0.2.1:443"
        }
        val manager = manager(dataStore, InMemoryUrnetworkConfigStore(), fptnStore = null)

        manager.import(
            minimalBackup(
                operaRegion = "XX",
                fptnToken = "token-without-store",
                gfVpnOptions = GfVpnOptions.DEFAULT.encode(),
            ),
            setOf(BackupCategory.GENERAL_SETTINGS),
        )
        manager.import(
            minimalBackup(operaSelection = "unsupported"),
            setOf(BackupCategory.GENERAL_SETTINGS),
        )
        manager.import(
            minimalBackup(operaServerAddress = "not an Opera endpoint"),
            setOf(BackupCategory.GENERAL_SETTINGS),
        )

        val prefs = dataStore.data.first()
        assertEquals("EU", prefs[SettingsKeys.OPERA_REGION])
        assertEquals("first", prefs[SettingsKeys.OPERA_SELECTION])
        assertNull(prefs[SettingsKeys.OPERA_SERVER_ADDRESS])
        assertEquals(GfVpnOptions.DEFAULT.encode(), prefs[SettingsKeys.GFVPN_OPTIONS])
    }

    @Test
    fun `export general settings tolerates unavailable FPTN store`() = runTest {
        val manager = manager(MemoryPreferencesDataStore(), InMemoryUrnetworkConfigStore(), fptnStore = null)

        assertNull(manager.export(setOf(BackupCategory.GENERAL_SETTINGS)).settings.fptnToken)
    }

    private fun manager(
        preferences: DataStore<Preferences>,
        urnetwork: InMemoryUrnetworkConfigStore,
        fptnStore: FptnConfigStore? = null,
    ): AppBackupManager {
        val warpStore = mockk<WarpConfigSlotStore> {
            every { slots() } returns flowOf(emptyList())
        }
        val splitRuleDao = mockk<AppSplitRuleDao> {
            every { observeAll() } returns flowOf(emptyList())
        }
        return AppBackupManager(
            ozeroSettings = preferences,
            warpSlotStore = warpStore,
            urnetworkStore = urnetwork,
            splitRuleDao = splitRuleDao,
            fptnStore = fptnStore,
            masqueStore = mockk<MasqueProfileStore>(relaxed = true),
        )
    }

    private fun minimalBackup(
        operaRegion: String? = null,
        operaSelection: String? = null,
        operaServerAddress: String? = null,
        fptnToken: String? = null,
        gfVpnOptions: String? = null,
    ) = AppBackupData(
        exportedAt = "2026-01-01T00:00:00Z",
        settings = BackupSettings(
            splitMode = null,
            ipv6Enabled = null,
            autoStart = null,
            manualEngine = null,
            bydpiWinningArgs = null,
            urnetworkEnabled = null,
            urnetworkJwt = null,
            customDnsServers = null,
            hostsMode = null,
            hostsList = null,
            uiLocaleTag = null,
            appMode = null,
            operaRegion = operaRegion,
            operaSelection = operaSelection,
            operaServerAddress = operaServerAddress,
            fptnToken = fptnToken,
            gfVpnOptions = gfVpnOptions,
        ),
        urnetwork = ru.ozero.corebackup.BackupUrnetwork(),
        warpSlots = emptyList(),
        splitRules = emptyList(),
    )

    private class MemoryPreferencesDataStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)
        override val data: Flow<Preferences> get() = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            return transform(state.value).also { state.value = it }
        }
    }
}
