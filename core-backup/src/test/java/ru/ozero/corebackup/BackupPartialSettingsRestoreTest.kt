package ru.ozero.corebackup

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals

class BackupPartialSettingsRestoreTest {
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }
    private val manager = AppBackupManager(store, mockk(), mockk(), mockk())
    private val general = setOf(BackupCategory.GENERAL_SETTINGS)
    private val encoded = GfVpnOptions(autoUpdate = false, simultaneousConnections = 2).encode()

    private suspend fun exportAndRead(source: Preferences): AppBackupData {
        store.data.value = source
        val bytes = AppBackupSerializer.serializeEncrypted(manager.export(general))
        return AppBackupSerializer.deserializeAuto(bytes).also {
            assertEquals(general, BackupCategory.availableIn(it))
        }
    }

    @Test
    fun explicitFalseAloneRestoresWithoutReplacingOtherPreferences() = runTest {
        val backup = exportAndRead(preferencesOf(SettingsKeys.OPERA_AUTO_ENABLED to false))
        store.data.value = preferencesOf(SettingsKeys.OPERA_AUTO_ENABLED to true, SettingsKeys.GFVPN_OPTIONS to encoded)
        manager.import(backup, BackupCategory.availableIn(backup))
        assertEquals(false, store.data.value[SettingsKeys.OPERA_AUTO_ENABLED])
        assertEquals(encoded, store.data.value[SettingsKeys.GFVPN_OPTIONS])
    }

    @Test
    fun encodedOptionsAloneSurviveRestoreAndOlderBackupWithoutThem() = runTest {
        val backup = exportAndRead(preferencesOf(SettingsKeys.GFVPN_OPTIONS to encoded))
        store.data.value = preferencesOf(SettingsKeys.OPERA_AUTO_ENABLED to true)
        manager.import(backup, BackupCategory.availableIn(backup))
        assertEquals(encoded, store.data.value[SettingsKeys.GFVPN_OPTIONS])
        val legacy = AppBackupSerializer.deserialize("""{"version":1,"settings":{"ipv6Enabled":false}}""")
        manager.import(legacy, BackupCategory.availableIn(legacy))
        assertEquals(false, store.data.value[SettingsKeys.IPV6_ENABLED])
        assertEquals(true, store.data.value[SettingsKeys.OPERA_AUTO_ENABLED])
        assertEquals(encoded, store.data.value[SettingsKeys.GFVPN_OPTIONS])
    }

    @Test
    fun legacySplitModeAndRulesAreEachSelectableWithoutTheOther() {
        val modeOnly = AppBackupSerializer.deserialize("""{"version":1,"settings":{"splitMode":"ALLOWLIST"}}""")
        val rulesOnly = AppBackupSerializer.deserialize(
            """{"version":1,"splitRules":[{"packageName":"test.example.app"}]}""",
        )
        val split = setOf(BackupCategory.SPLIT_TUNNEL)
        assertEquals(split, BackupCategory.availableIn(modeOnly))
        assertEquals(split, BackupCategory.availableIn(rulesOnly))
        assertEquals(false, rulesOnly.splitRules.single().isExcluded)
        assertEquals(emptySet(), BackupCategory.availableIn(AppBackupSerializer.deserialize("""{"version":1}""")))
    }
}
