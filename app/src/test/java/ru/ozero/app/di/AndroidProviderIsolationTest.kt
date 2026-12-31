package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxsubscription.GroupSeeder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AndroidProviderIsolationTest {
    private lateinit var db: SingboxDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SingboxDatabase::class.java).build()
    }

    @After fun close() {
        db.close()
    }

    @Test fun `same names retain separate groups and deleted builtin stays deleted`() = runBlocking {
        val presets = (1..9).map { index ->
            val id = "cp-" + index.toString().padStart(3, '0')
            GroupSeeder.PresetGroup("Same", "https://builtin.example/$id", "singbox", id)
        }
        val packs = presets.map { preset ->
            val id = preset.id.uppercase()
            CyberportalPack(id, preset.name, "${CyberportalCatalog.ORIGIN}/$id")
        }
        val identities = presets.map { BuiltinSubscriptionIdentity.Preset(it.provider, it.id, it.url) }
        val history = SingboxPresetSeedHistory(MemoryStore(), { identities }) { presets.map { it.url } }
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val seeder = GroupSeeder(groups, history)
        seeder.seedPresetsAutomatically(presets)
        saveCyberportalPacks(db, groups, packs)

        val initial = groups.getAll()
        assertEquals(18, initial.size)
        assertEquals(18, initial.map { it.id }.toSet().size)
        assertEquals(9, identities.map { it.key }.toSet().size)
        assertEquals(identities.map { it.key }.toSet(), history.keys())
        presets.zip(packs).forEach { (preset, pack) ->
            val builtin = requireNotNull(groups.getByUrl(preset.url))
            val portal = requireNotNull(groups.getByUrl(pack.url))
            assertEquals(builtin.name, portal.name)
            assertTrue(builtin.isBuiltin)
            assertFalse(portal.isBuiltin)
            assertTrue(builtin.id != portal.id)
        }
        initial.forEachIndexed { index, group ->
            groups.update(group.copy(autoUpdate = false, autoUpdateDelay = 100 + index, allowInsecureTls = true))
            profiles.insert(
                ProxyProfile(
                    groupId = group.id, name = "node-$index", beanBlob = byteArrayOf(index.toByte()), protocolType = 1,
                ),
            )
        }
        val expectedGroups = groups.getAll()
        val expectedProfiles = expectedGroups.associate { it.id to profiles.getByGroupId(it.id) }
        seeder.seedPresetsAutomatically(presets)
        saveCyberportalPacks(db, groups, packs)
        assertEquals(expectedGroups, groups.getAll())
        expectedProfiles.forEach { (id, expected) -> assertEquals(expected, profiles.getByGroupId(id)) }

        val removed = requireNotNull(groups.getByUrl(presets.first().url))
        val removedProfile = expectedProfiles.getValue(removed.id).single()
        seeder.deleteGroup(removed) {}
        seeder.seedPresetsAutomatically(presets)
        saveCyberportalPacks(db, groups, packs)
        assertNull(groups.getById(removed.id))
        assertNull(profiles.getById(removedProfile.id))
        assertEquals(expectedGroups.filterNot { it.id == removed.id }, groups.getAll())
        expectedProfiles.filterKeys { it != removed.id }.forEach { (id, expected) ->
            assertEquals(expected, profiles.getByGroupId(id))
        }
        assertTrue(groups.getByUrl(packs.first().url) != null)
    }

    private class MemoryStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> get() = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            state.value = transform(state.value)
            return state.value
        }
    }
}
