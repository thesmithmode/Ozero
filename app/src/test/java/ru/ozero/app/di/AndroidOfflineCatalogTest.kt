package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.app.ui.settings.engines.singbox.updateProbeResultIfCurrent
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
import ru.ozero.singboxfmt.BundledSubscriptionProfiles
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxsubscription.BundledProfileInstaller
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AndroidOfflineCatalogTest : SingboxBackupStoreTestFixture() {
    private val cipher = object : ProfileBlobCipher {
        override fun encrypt(bytes: ByteArray) = bytes.reversedArray()
        override fun decrypt(bytes: ByteArray) = bytes.reversedArray()
    }

    private fun fixtureBundle(
        approved: Map<BuiltinSubscriptionIdentity.Preset, String>,
        supplied: Map<BuiltinSubscriptionIdentity.Preset, String> = approved,
    ): BundledSubscriptionProfiles {
        val trusted = approved.mapValues { (_, text) ->
            val bytes = text.encodeToByteArray()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            BundledSubscriptionProfiles.Release(7, bytes.size, hash)
        }
        return BundledSubscriptionProfiles(trusted, supplied.mapValues { (_, text) ->
            BundledSubscriptionProfiles.Payload(7, text.encodeToByteArray())
        })
    }

    // Freeport alive.txt layout, entirely synthetic UUIDs, hosts and labels.
    private val links = listOf(
        "vless://00000000-0000-4000-8000-000000000001@first.example:443?type=tcp&security=none#alive-1",
        "vless://00000000-0000-4000-8000-000000000002@second.example:443?type=tcp&security=none#alive-2",
    )
    private val source = BuiltinSubscriptionIdentity.Preset("fixture", "main", "https://new.example/list")
    private val approved = fixtureBundle(
        mapOf(
            source to links.joinToString("\n"),
            source.copy(provider = "other", id = "extra", url = "https://extra.example/list") to
                "vless://00000000-0000-4000-8000-000000000003@outside.example:443?type=tcp#outside",
        ),
    )

    @Test
    fun `a substituted valid starter body leaves the builtin empty`() = runBlocking {
        val db = database()
        val invalid = fixtureBundle(mapOf(source to links.first()), mapOf(source to links.first().replace("first", "other")))
        seed(db, Prefs(), SECOND, invalid)
        val group = checkNotNull(db.subscriptionGroupDao().getByUrl(source.url))
        assertEquals(0, group.lastServerCount)
        assertEquals(0, db.proxyProfileDao().countByGroupId(group.id))
    }

    @Test
    fun `first smaller response needs matching confirmation before replacing bundled profiles`() = runBlocking {
        val db = database()
        seed(db, Prefs(), SECOND, approved)
        val groups = db.subscriptionGroupDao()
        val group = checkNotNull(groups.getByUrl(source.url))
        val dao = ProtectedProxyProfileDao(db.proxyProfileDao(), cipher)
        val original = dao.getByGroupId(group.id)
        assertEquals(2, original.size)
        val headers = mutableListOf<String?>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            headers.add(chain.request().header("Cache-Control"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(links[headers.lastIndex].toResponseBody()).build()
        }.build()
        assertTrue(RawUpdater(http, groups, dao, database = db).refresh(group).isFailure)
        assertEquals(listOf(null, "no-cache"), headers)
        assertEquals(original, dao.getByGroupId(group.id))
        assertEquals(0L, groups.getById(group.id)?.lastUpdated)
    }

    @Test
    fun `filling an empty group invalidates a refresh started against the empty snapshot`() = runBlocking {
        val db = database()
        val prefs = Prefs()
        seed(db, prefs, SECOND)
        val groups = db.subscriptionGroupDao()
        val group = checkNotNull(groups.getByUrl(source.url))
        assertEquals(1, groups.tryBeginRefresh(group.id, group.refreshGeneration, 123L))
        val claimed = checkNotNull(groups.getById(group.id))
        seed(db, prefs, SECOND, approved)
        val filled = checkNotNull(groups.getById(group.id))
        assertTrue(filled.refreshGeneration > claimed.refreshGeneration)
        assertEquals(2, filled.lastServerCount)
        assertEquals(0L, filled.lastUpdated)
    }

    @Test
    fun `later bundle fills an empty builtin only once and respects deletions`() = runBlocking {
        val db = database()
        val prefs = Prefs()
        seed(db, prefs, SECOND)
        val groups = db.subscriptionGroupDao()
        val group = checkNotNull(groups.getByUrl(source.url)).copy(autoUpdate = false, autoUpdateDelay = 720)
        groups.update(group)
        prefs.edit { it[SINGBOX_AUTO_GROUP_KEY] = group.id }
        seed(db, prefs, SECOND, approved)
        assertEquals(group.copy(lastServerCount = 2), groups.getById(group.id))
        assertEquals(group.id, prefs.data.first()[SINGBOX_AUTO_GROUP_KEY])
        val profiles = db.proxyProfileDao()
        assertEquals(2, profiles.countByGroupId(group.id))
        profiles.deleteByGroupId(group.id)
        seed(db, prefs, SECOND, approved)
        assertEquals(0, profiles.countByGroupId(group.id))
        groups.delete(checkNotNull(groups.getById(group.id)))
        seed(db, prefs, SECOND, approved)
        assertEquals(null, groups.getByUrl(source.url))
    }

    @Test
    fun `offline install seeds only the supplied sources and never invents profiles`() = runBlocking {
        val db = database()
        val prefs = Prefs()
        seed(db, prefs, """{"version":1,"groups":[]}""")
        assertTrue(db.subscriptionGroupDao().getAll().isEmpty())
        seed(db, prefs, FIRST)
        val group = db.subscriptionGroupDao().getAll().single()
        assertTrue(group.isBuiltin)
        assertEquals("https://old.example/list", group.subscriptionUrl)
        assertEquals(0L, group.lastUpdated)
        assertTrue(db.proxyProfileDao().getAllFlow().first().isEmpty())
        prefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = SingboxEngine.SELECTED_AUTO }
        val engine = SingboxEngine(context, prefs, db.proxyProfileDao(), db.proxyChainDao())
        assertEquals(null, engine.buildManualConfigAwaitingStorage(null))
    }

    @Test
    fun `offline Freeport candidates enter Auto only for their approved source and need individual probes`() = runBlocking {
        val db = database()
        val prefs = Prefs()
        seed(db, prefs, SECOND, approved)
        val group = db.subscriptionGroupDao().getAll().single { it.subscriptionUrl == source.url }
        val dao = ProtectedProxyProfileDao(db.proxyProfileDao(), cipher)
        val raw = db.proxyProfileDao().getAllFlow().first()
        assertTrue(raw.all { ProfileBlobStorage(cipher).isSealed(it.beanBlob) })
        val candidates = dao.getAllFlow().first()
        assertEquals(2, group.lastServerCount)
        assertEquals(0L, group.lastUpdated)
        assertEquals(setOf("alive-1", "alive-2"), candidates.map { it.name }.toSet())
        assertTrue(candidates.all { it.groupId == group.id && it.lastProbeAt == 0L && it.latencyMs == -1 })
        prefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = SingboxEngine.SELECTED_AUTO }
        val engine = SingboxEngine(context, prefs, dao, db.proxyChainDao())
        val auto = engine.buildManualConfigAwaitingStorage(null) as EngineConfig.Singbox
        assertEquals(candidates.map { it.id }.toSet(), auto.autoSelectProfileIds.toSet())

        db.subscriptionGroupDao().update(group.copy(lastUpdated = 900L))
        dao.updateProbeResultIfCurrent(expected = candidates.first(), latency = 12, error = null)
        seed(db, prefs, SECOND, approved)
        val saved = dao.getAllFlow().first().associateBy { it.id }
        assertEquals(2, saved.size)
        val checked = saved.getValue(candidates.first().id)
        assertEquals(12, checked.latencyMs)
        assertTrue(checked.lastProbeAt > 900L)
        assertEquals(candidates.last(), saved.getValue(candidates.last().id))
        assertEquals(900L, db.subscriptionGroupDao().getById(group.id)?.lastUpdated)
    }

    @Test
    fun `new bundle migrates the mirror without replacing the accepted profile or manual settings`() = runBlocking {
        val file = context.cacheDir.resolve("offline-catalog.preferences_pb")
        val name = "offline-catalog.db"
        context.deleteDatabase(name)
        file.delete()
        suspend fun open(block: suspend (SingboxDatabase, DataStore<Preferences>) -> Unit) {
            val job = SupervisorJob()
            val prefs = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
            val db = Room.databaseBuilder(context, SingboxDatabase::class.java, name).build()
            try {
                block(db, prefs)
            } finally {
                db.close()
                job.cancelAndJoin()
            }
        }
        try {
            var groupId = 0L
            var profileId = 0L
            open { db, prefs ->
                seed(db, prefs, FIRST)
                val group = db.subscriptionGroupDao().getAll().single()
                groupId = group.id
                db.subscriptionGroupDao().update(
                    group.copy(autoUpdate = false, autoUpdateDelay = 720, lastUpdated = 900, lastServerCount = 1),
                )
                profileId = db.proxyProfileDao().insert(row(groupId, "Accepted"))
                prefs.edit {
                    it[SINGBOX_AUTO_GROUP_KEY] = groupId
                    it[SINGBOX_PINNED_PROFILE_KEY] = profileId
                    it[SingboxProbeService.SELECTED_PROFILE_KEY] = profileId
                    it[singboxExcludedCountriesKey(groupId)] = setOf("DE")
                }
            }
            repeat(2) {
                open { db, prefs ->
                    seed(db, prefs, SECOND)
                    val groups = db.subscriptionGroupDao().getAll()
                    assertEquals(2, groups.size)
                    val migrated = groups.single { it.id == groupId }
                    assertEquals("https://new.example/list", migrated.subscriptionUrl)
                    assertEquals(1L, migrated.refreshGeneration)
                    assertEquals(900L, migrated.lastUpdated)
                    assertEquals(1, migrated.lastServerCount)
                    assertEquals(false, migrated.autoUpdate)
                    assertEquals(720, migrated.autoUpdateDelay)
                    assertEquals("https://extra.example/list", groups.single { it.id != groupId }.subscriptionUrl)
                    assertEquals(row(groupId, "Accepted").copy(id = profileId), db.proxyProfileDao().getAllFlow().first().single())
                    val stored = prefs.data.first()
                    assertEquals(groupId, stored[SINGBOX_AUTO_GROUP_KEY])
                    assertEquals(profileId, stored[SINGBOX_PINNED_PROFILE_KEY])
                    assertEquals(profileId, stored[SingboxProbeService.SELECTED_PROFILE_KEY])
                    assertEquals(setOf("DE"), stored[singboxExcludedCountriesKey(groupId)])
                }
            }
        } finally {
            context.deleteDatabase(name)
            file.delete()
        }
    }

    private suspend fun seed(
        db: SingboxDatabase, prefs: DataStore<Preferences>, json: String,
        starters: BundledSubscriptionProfiles = BundledSubscriptionProfiles.bundled,
    ) {
        val presets = parseBundledSingboxGroups(json)
        val history = SingboxPresetSeedHistory(prefs, {
            presets.map { BuiltinSubscriptionIdentity.Preset(it.provider, it.id, it.url, it.previousUrls) }
        }) { presets.map { it.url } }
        val installer = BundledProfileInstaller(db, ProtectedProxyProfileDao(db.proxyProfileDao(), cipher), starters)
        GroupSeeder(db.subscriptionGroupDao(), history, installer).seedPresetsAutomatically(presets)
    }

    private companion object {
        const val FIRST = """{"version":1,"groups":[
            {"provider":"fixture","id":"main","name":"Main","url":"https://old.example/list"}]}"""
        const val SECOND = """{"version":2,"groups":[
            {"provider":"fixture","id":"main","name":"Main","url":"https://new.example/list",
             "previousUrls":["https://old.example/list"]},
            {"provider":"fixture","id":"extra","name":"Extra","url":"https://extra.example/list"}]}"""
    }
}
