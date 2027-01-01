package ru.ozero.app.di

import android.content.Context
import android.content.res.AssetManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.room.withTransaction
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.SINGBOX_UNAVAILABLE_PIN
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.enginesingbox.singboxPinIdentity
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.RestoreCommitDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxBackupPolicyBoundaryTest {
    @Test
    fun `export preserves valid pin and automatic states but rejects conflicting pin selection`() = runBlocking<Unit> {
        val saved = row(11L, 1L, "saved")
        for (selected in listOf<Long?>(null, -1L, 12L)) {
            val prefs = mutablePreferencesOf(SINGBOX_PINNED_PROFILE_KEY to saved.id).apply {
                selected?.let { this[SingboxProbeService.SELECTED_PROFILE_KEY] = it }
            }
            withExportStore(prefs, rows = listOf(saved, row(12L, 1L, "other"))) { backup ->
                assertFailsWith<IllegalArgumentException> { backup.export() }
            }
        }
        for (selected in listOf(-1L, saved.id)) {
            val prefs = mutablePreferencesOf(SingboxProbeService.SELECTED_PROFILE_KEY to selected).apply {
                if (selected == saved.id) this[SINGBOX_PINNED_PROFILE_KEY] = saved.id
            }
            withExportStore(prefs, rows = listOf(saved)) { backup ->
                val json = JSONObject(requireNotNull(backup.export()).json)
                assertEquals(selected, json.getLong("selected"))
                assertEquals(selected == saved.id, json.has("pinnedProfile"))
            }
        }
        val missing = mutablePreferencesOf(
            SingboxProbeService.SELECTED_PROFILE_KEY to SINGBOX_UNAVAILABLE_PIN,
            SINGBOX_PINNED_PROFILE_KEY to SINGBOX_UNAVAILABLE_PIN,
        )
        withExportStore(missing) { backup ->
            assertTrue(JSONObject(requireNotNull(backup.export()).json).getBoolean("missingPinnedProfile"))
        }
        val stale = mutablePreferencesOf(
            SingboxProbeService.SELECTED_PROFILE_KEY to saved.id,
            SINGBOX_PINNED_PROFILE_KEY to saved.id,
            SINGBOX_PIN_IDENTITY_KEY to requireNotNull(row(11L, 1L, "previous").singboxPinIdentity()),
        )
        withExportStore(stale, rows = listOf(saved)) { backup ->
            val json = JSONObject(requireNotNull(backup.export()).json)
            assertTrue(json.getBoolean("missingPinnedProfile"))
            assertFalse(json.has("selected"))
            assertFalse(json.has("pinnedProfile"))
        }
    }

    @Test
    fun `export refuses an automatic group that has already been removed`() = runBlocking<Unit> {
        val prefs = mutablePreferencesOf().apply {
            RestoredAutoPolicy(2L, null, emptyMap()).write(this)
        }
        withExportStore(prefs) { backup ->
            val error = assertFailsWith<IllegalArgumentException> { backup.export() }
            assertEquals("Sing-box automatic group no longer matches the saved groups", error.message)
        }
    }

    @Test
    fun `export omits empty exclusions restored from a backup`() = runBlocking<Unit> {
        val prefs = mutablePreferencesOf().apply {
            RestoredAutoPolicy(1L, null, mapOf(1L to emptySet(), 2L to setOf("US", "DE"))).write(this)
        }
        withExportStore(prefs, listOf(group(1L), group(2L))) { backup ->
            val json = JSONObject(requireNotNull(backup.export()).json)
            assertEquals(1L, json.getLong("autoGroup"))
            val excluded = json.getJSONObject("autoExcludedCountries")
            assertFalse(excluded.has("1"))
            val countries = excluded.getJSONArray("2")
            assertEquals(listOf("DE", "US"), (0 until countries.length()).map(countries::getString))
        }
    }

    @Test
    fun `export refuses a stored profile with a different protocol than its metadata`() = runBlocking<Unit> {
        val inconsistent = row(11L, 1L, "previous").copy(protocolType = PersistedProtocol.VLESS.id)
        withExportStore(mutablePreferencesOf(), rows = listOf(inconsistent)) { backup ->
            val error = assertFailsWith<IllegalArgumentException> { backup.export() }
            assertEquals("Saved sing-box profile does not match its declared protocol", error.message)
        }
    }

    @Test
    fun `explicit nonpositive group identifiers are rejected before opening preset assets`() = runBlocking<Unit> {
        val context = mockk<Context>()
        val store = SingboxBackupStore(mockk(), MemoryPrefs(), context, mockk(), mockk())
        for (id in listOf(0, -1)) {
            val backup = BackupSingbox(
                """
                {"groups":[{"id":$id,"name":"Manual","url":"","builtIn":false,"autoUpdate":false,
                "delay":360,"whenConnected":false,"profiles":[]}],"chain":[]}
                """.trimIndent(),
            )
            val error = assertFailsWith<IllegalArgumentException> { store.prepareRestore(backup) }
            assertEquals("Invalid sing-box group reference", error.message)
        }
    }

    @Test
    fun `prepare treats explicit null auto settings as absent without writing data`() = runBlocking<Unit> {
        val context = mockk<Context>()
        val assets = mockk<AssetManager>()
        every { context.assets } returns assets
        every { assets.open("singbox/preset_groups.json") } answers { """{"groups":[]}""".byteInputStream() }
        val db = mockk<SingboxDatabase>()
        val preferences = mutablePreferencesOf(SINGBOX_PINNED_PROFILE_KEY to 7L)
        val data = MemoryPrefs(preferences)
        val store = SingboxBackupStore(db, data, context, mockk(), mockk())

        store.prepareRestore(BackupSingbox("""{"groups":[],"chain":[],"autoGroup":null,"pinnedProfile":null}"""))

        assertEquals(preferences, data.data.value)
        assertEquals(0, data.writes)
        coVerify { db wasNot Called }
    }

    @Test
    fun `prepare rejects an inconsistent pin before changing saved preferences or catalog`() = runBlocking<Unit> {
        val saved = row(11L, 1L, "saved")
        val other = row(12L, 1L, "other")
        val preferences = mutablePreferencesOf(SingboxProbeService.SELECTED_PROFILE_KEY to saved.id)
        lateinit var valid: String
        withExportStore(preferences, rows = listOf(saved, other)) { backup ->
            valid = requireNotNull(backup.export()).json
        }
        val context = mockk<Context>()
        val assets = mockk<AssetManager>()
        every { context.assets } returns assets
        every { assets.open("singbox/preset_groups.json") } answers { """{"groups":[]}""".byteInputStream() }
        val db = mockk<SingboxDatabase>()
        val data = MemoryPrefs(preferences)
        val store = SingboxBackupStore(db, data, context, mockk(), mockk())

        for (selected in listOf<Long?>(null, -1L, other.id)) {
            val inconsistent = JSONObject(valid).put("pinnedProfile", saved.id)
            if (selected == null) inconsistent.remove("selected") else inconsistent.put("selected", selected)
            val error = assertFailsWith<IllegalArgumentException> {
                store.prepareRestore(BackupSingbox(inconsistent.toString()))
            }
            assertEquals("Invalid sing-box pinned selection", error.message)
        }
        val pinned = JSONObject(valid).put("pinnedProfile", saved.id)
        store.prepareRestore(BackupSingbox(pinned.toString()))
        assertEquals(preferences, data.data.value)
        assertEquals(0, data.writes)
        coVerify { db wasNot Called }
    }

    @Test
    fun `restart recovery rolls back only state that still belongs to the failed restore`() = runBlocking<Unit> {
        val previous = row(11L, 1L, "previous")
        val attempted = row(22L, 2L, "attempted")
        val oldPolicy = RestoredAutoPolicy(
            1L, previous.id, mapOf(1L to setOf("US")), requireNotNull(previous.singboxPinIdentity()),
        )
        val pendingPolicy = RestoredAutoPolicy(
            2L, attempted.id, mapOf(2L to setOf("DE")), requireNotNull(attempted.singboxPinIdentity()),
        )
        val userPolicy = pendingPolicy.copy(excluded = mapOf(2L to setOf("FR")))
        val oldSelection = RestoredSelection(previous.id, previous.beanBlob)
        val recovery = SingboxRestoreRecovery(
            mockk<RestoreCommitDao>().also {
                coEvery { it.latest() } returns null
            }
        )

        for (edited in listOf(false, true)) {
            val values = mutablePreferencesOf()
            oldSelection.write(values)
            oldPolicy.write(values)
            val pendingSelection = RestoredSelection(attempted.id, attempted.beanBlob)
            SingboxRestoreRecovery.stage(values, "pending", pendingSelection, pendingPolicy)
            if (edited) values[singboxExcludedCountriesKey(2L)] = setOf("FR")

            val recovered = recovery.migrate(values)

            assertTrue(oldSelection.matches(recovered))
            assertEquals(if (edited) userPolicy else oldPolicy, RestoredAutoPolicy.read(recovered))
            assertFalse(recovery.shouldMigrate(recovered))
        }
    }

    @Test
    fun `refresh does not reconnect a valid pin to a different server that reused its id`() = runBlocking<Unit> {
        val previous = row(11L, 1L, "previous")
        val differentServer = row(11L, 1L, "replacement")
        val identity = requireNotNull(previous.singboxPinIdentity())
        val prefs = mutablePreferencesOf(SINGBOX_PIN_IDENTITY_KEY to identity).apply {
            this[SINGBOX_PINNED_PROFILE_KEY] = previous.id
            RestoredSelection(previous.id, previous.beanBlob).write(this)
        }
        val data = MemoryPrefs(prefs)
        val dao = mockk<ProxyProfileDao>()
        coEvery { dao.getById(previous.id) } returns differentServer
        coEvery { dao.getByGroupId(previous.groupId) } returns listOf(differentServer)

        reconcileSubscriptionSelection(data, dao)

        val actual = data.data.value
        assertEquals(identity, actual[SINGBOX_PIN_IDENTITY_KEY])
        assertEquals(SINGBOX_UNAVAILABLE_PIN, actual[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(SINGBOX_UNAVAILABLE_PIN, actual[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(actual[SingboxProbeService.BEAN_KEY])
    }

    private suspend fun withExportStore(
        prefs: Preferences,
        groups: List<SubscriptionGroup> = listOf(group(1L)),
        rows: List<ProxyProfile> = emptyList(),
        block: suspend (SingboxBackupStore) -> Unit,
    ) {
        val db = mockk<SingboxDatabase>()
        val groupDao = mockk<SubscriptionGroupDao>()
        val profileDao = mockk<ProxyProfileDao>()
        val chainDao = mockk<ProxyChainDao>()
        every { db.proxyChainDao() } returns chainDao
        coEvery { groupDao.getAll() } returns groups
        coEvery { profileDao.getByGroupId(any()) } coAnswers {
            rows.filter { it.groupId == firstArg<Long>() }
        }
        coEvery { profileDao.getById(any()) } coAnswers { rows.firstOrNull { it.id == firstArg<Long>() } }
        coEvery { chainDao.getAll() } returns emptyList()

        mockkStatic("androidx.room.RoomDatabaseKt")
        try {
            coEvery { db.withTransaction(any<suspend () -> BackupSingbox?>()) } coAnswers {
                secondArg<suspend () -> BackupSingbox?>().invoke()
            }
            block(SingboxBackupStore(db, MemoryPrefs(prefs), mockk(), profileDao, groupDao))
        } finally {
            unmockkStatic("androidx.room.RoomDatabaseKt")
        }
    }

    private fun group(id: Long) = SubscriptionGroup(id = id, name = "Group $id", subscriptionUrl = "")

    private fun row(id: Long, group: Long, server: String) = ProxyProfile(
        id = id, groupId = group, name = server, protocolType = 2,
        beanBlob = KryoSerializer.serialize(
            TrojanBean().apply {
                serverAddress = "$server.invalid"
                serverPort = 443
                password = "synthetic-fixture"
            }
        ),
    )

    private class MemoryPrefs(initial: Preferences = mutablePreferencesOf()) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        var writes = 0
            private set

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            writes++
            return transform(data.value).also { data.value = it }
        }
    }
}
