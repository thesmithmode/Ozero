package ru.ozero.corebackup

import androidx.datastore.preferences.core.edit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SettingsKeys

class AppBackupManagerRoutingTest {

    private val fixture = AppBackupManagerFixture()

    @Test
    fun `export — split rules из DAO`() = runTest {
        fixture.splitDao.rules.value = listOf(AppSplitRule("com.a", true), AppSplitRule("com.b", false))
        val data = fixture.manager.export()
        assertEquals(2, data.splitRules.size)
        assertEquals("com.a", data.splitRules[0].packageName)
    }

    @Test
    fun `export categories — только WARP — остальные пустые`() = runTest {
        fixture.ozeroDs.edit { it[SettingsKeys.SPLIT_MODE] = "per_app" }
        fixture.warpStore.slots.value = listOf(fixture.sampleWarpSlot)
        fixture.urnStore.inject { it.copy(byJwt = "jwt") }
        fixture.splitDao.rules.value = listOf(AppSplitRule("com.x", true))

        val data = fixture.manager.export(setOf(BackupCategory.WARP))

        assertEquals(1, data.warpSlots.size)
        assertNull(data.settings.splitMode)
        assertNull(data.urnetwork.byJwt)
        assertTrue(data.splitRules.isEmpty())
        assertNull(data.strategy)
    }

    @Test
    fun `import split mode only when split tunnel category is selected`() = runTest {
        fixture.ozeroDs.edit { it[SettingsKeys.SPLIT_MODE] = "existing" }
        val data = fixture.makeMinimalBackup().copy(
            settings = BackupSettings(
                splitMode = "ALLOWLIST",
                ipv6Enabled = true,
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
            ),
        )

        fixture.manager.import(data, setOf(BackupCategory.GENERAL_SETTINGS))
        assertEquals("existing", fixture.ozeroDs.data.first()[SettingsKeys.SPLIT_MODE])

        fixture.manager.import(data, setOf(BackupCategory.SPLIT_TUNNEL))
        assertEquals("ALLOWLIST", fixture.ozeroDs.data.first()[SettingsKeys.SPLIT_MODE])
    }

    @Test
    fun `export distinguishes an empty routing policy from an excluded split tunnel category`() = runTest {
        val selected = fixture.manager.export(setOf(BackupCategory.SPLIT_TUNNEL))
        val excluded = fixture.manager.export(setOf(BackupCategory.GENERAL_SETTINGS))

        assertEquals("", selected.settings.routingConfigJson)
        assertNull(excluded.settings.routingConfigJson)
    }

    @Test
    fun `routing policy is restored only with split tunnel and empty policy clears it`() = runTest {
        val policy = """{"version":3,"groups":[]}"""
        fixture.ozeroDs.edit { it[SettingsKeys.ROUTING_CONFIG_JSON] = policy }
        val split = setOf(BackupCategory.SPLIT_TUNNEL)
        val encrypted = AppBackupSerializer.serializeEncrypted(fixture.manager.export(split))
        val backup = AppBackupSerializer.deserializeAuto(encrypted)
        assertEquals(policy, backup.settings.routingConfigJson)

        fixture.ozeroDs.edit { it[SettingsKeys.ROUTING_CONFIG_JSON] = "existing" }
        fixture.manager.import(backup, setOf(BackupCategory.GENERAL_SETTINGS))
        assertEquals("existing", fixture.ozeroDs.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
        fixture.manager.import(backup, split)
        assertEquals(policy, fixture.ozeroDs.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])

        val legacy = backup.copy(settings = backup.settings.copy(routingConfigJson = null))
        fixture.manager.import(legacy, split)
        assertEquals(policy, fixture.ozeroDs.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
        val cleared = backup.copy(settings = backup.settings.copy(routingConfigJson = ""))
        fixture.manager.import(cleared, split)
        assertNull(fixture.ozeroDs.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
    }

    @Test
    fun `import — split rules — удаляет отсутствующие, добавляет новые`() = runTest {
        fixture.splitDao.rules.value = listOf(AppSplitRule("com.old", true), AppSplitRule("com.keep", false))
        val data = fixture.makeMinimalBackup().copy(
            splitRules = listOf(BackupSplitRule("com.keep", false), BackupSplitRule("com.new", true)),
        )
        fixture.manager.import(data)
        val packages = fixture.splitDao.rules.value.map { it.packageName }
        assertFalse("com.old" in packages)
        assertTrue("com.keep" in packages)
        assertTrue("com.new" in packages)
    }

    @Test
    fun `import split tunnel with empty rules clears existing package rules`() = runTest {
        fixture.splitDao.rules.value = listOf(
            AppSplitRule("com.old", true),
            AppSplitRule("com.keep", false),
        )
        val backup = fixture.makeMinimalBackup()
        val data = backup.copy(
            settings = backup.settings.copy(splitMode = "ALLOWLIST"),
            splitRules = emptyList(),
        )

        fixture.manager.import(data, setOf(BackupCategory.SPLIT_TUNNEL))

        assertEquals("ALLOWLIST", fixture.ozeroDs.data.first()[SettingsKeys.SPLIT_MODE])
        assertTrue(fixture.splitDao.rules.value.isEmpty())
    }

    @Test
    fun `failed replacement preserves split tunnel mode`() = runTest {
        fixture.ozeroDs.edit { it[SettingsKeys.SPLIT_MODE] = "BLOCKLIST" }
        fixture.splitDao.failReplacement = true
        val backup = fixture.makeMinimalBackup()
        val data = backup.copy(settings = backup.settings.copy(splitMode = "ALLOWLIST"))

        assertFailsWith<IllegalStateException> { fixture.manager.import(data, setOf(BackupCategory.SPLIT_TUNNEL)) }

        assertEquals("BLOCKLIST", fixture.ozeroDs.data.first()[SettingsKeys.SPLIT_MODE])
    }
}
