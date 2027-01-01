package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.app.vpn.singboxRuntimeFingerprint
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.SINGBOX_UNAVAILABLE_PIN
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxStateTransitionMatrixTest {
    private val db = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), SingboxDatabase::class.java,
    ).allowMainThreadQueries().build()
    private val cipher = object : ProfileBlobCipher {
        override fun encrypt(bytes: ByteArray) = bytes.reversedArray()
        override fun decrypt(bytes: ByteArray) = bytes.reversedArray()
    }

    @After fun close() = db.close()

    @Test fun upgradeKeepsEmptyAndSealedUrlsWhileProtectingLegacyUrl() = runBlocking<Unit> {
        val raw = db.subscriptionGroupDao()
        val empty = raw.insert(SubscriptionGroup(name = "empty", subscriptionUrl = ""))
        val legacyUrl = "https://example.invalid/legacy"
        val legacy = raw.insert(SubscriptionGroup(name = "legacy", subscriptionUrl = legacyUrl))
        val sealedUrl = SubscriptionUrlStorage(cipher).seal("https://example.invalid/sealed")
        val sealed = raw.insert(SubscriptionGroup(name = "sealed", subscriptionUrl = sealedUrl))
        upgradeSingboxStorage(db.openHelper.writableDatabase, cipher)
        assertEquals("", raw.getById(empty)!!.subscriptionUrl)
        assertEquals(sealedUrl, raw.getById(sealed)!!.subscriptionUrl)
        val protectedUrl = raw.getById(legacy)!!.subscriptionUrl
        assertTrue(SubscriptionUrlStorage(cipher).isSealed(protectedUrl))
        assertEquals(legacyUrl, ProtectedSubscriptionGroupDao(raw, cipher).getById(legacy)!!.subscriptionUrl)
        upgradeSingboxStorage(db.openHelper.writableDatabase, cipher)
        assertEquals(protectedUrl, raw.getById(legacy)!!.subscriptionUrl)
    }

    @Test fun restoreRollsBackOnlyUnmodifiedPolicyAndCleansJournal() {
        val old = RestoredAutoPolicy(1L, 3L, mapOf(1L to setOf("US")), "old")
        val staged = RestoredAutoPolicy(2L, 4L, mapOf(2L to setOf("DE")), "new")
        for (committed in listOf(false, true)) {
            val values = mutablePreferencesOf()
            old.write(values)
            RestoredSelection(3L, byteArrayOf(1)).write(values)
            SingboxRestoreRecovery.stage(values, "token", RestoredSelection(4L, byteArrayOf(2)), staged)
            SingboxRestoreRecovery.finish(values, "token", committed)
            assertEquals(if (committed) staged else old, RestoredAutoPolicy.read(values))
            assertEquals(if (committed) 4L else 3L, values[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertFalse(values.asMap().keys.any { it.name.startsWith("restore.pending.") })
        }
        val malformed = mutablePreferencesOf(stringPreferencesKey("singbox_auto_excluded_countries_bad") to "DE")
        assertTrue(RestoredAutoPolicy.read(malformed).excluded.isEmpty())
    }

    @Test fun invalidPinIdentityDoesNotAdoptReusedProfile() = runBlocking<Unit> {
        val store = MemoryStore()
        val profile = profile(42)
        val dao = mockk<ProxyProfileDao>()
        coEvery { dao.getById(42L) } returns profile
        store.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = 42L
            it[SINGBOX_PINNED_PROFILE_KEY] = 42L
            it[SINGBOX_PIN_IDENTITY_KEY] = "invalid:identity"
            it[SingboxProbeService.BEAN_KEY] = byteArrayOf(9)
        }
        reconcileSubscriptionSelection(store, dao)
        val prefs = store.data.first()
        assertEquals(SINGBOX_UNAVAILABLE_PIN, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(SINGBOX_UNAVAILABLE_PIN, prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals("invalid:identity", prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertNull(prefs[SingboxProbeService.BEAN_KEY])
        coVerify(exactly = 0) { dao.getByGroupId(any()) }
    }

    @Test fun trustedHistoryNormalizesCatalogWhitespaceAndRejectsBlankLookup() = runBlocking<Unit> {
        val url = "https://example.invalid/sub"
        val store = MemoryStore()
        val history = SingboxPresetSeedHistory(store) { listOf("  $url  ") }
        val expected = requireNotNull(BuiltinSubscriptionPolicy.key(url, listOf("  $url  ")))
        assertNull(history.keyFor("  "))
        assertEquals(expected, history.keyFor(" $url "))
        history.remember(expected)
        assertEquals(setOf(expected), history.keys())
    }

    @Test fun fingerprintResolvesMissingRowsOnceAndRejectsIncompleteChain() = runBlocking<Unit> {
        val selected = profile(1)
        val chained = profile(2)
        val prefs = mutablePreferencesOf(SingboxProbeService.SELECTED_PROFILE_KEY to 1L)
        val chain = listOf(ProxyChainStep(profileId = 2L, userOrder = 0), ProxyChainStep(profileId = 2L, userOrder = 1))
        val calls = mutableListOf<Long>()
        val complete = singboxRuntimeFingerprint(prefs, listOf(selected), chain, resolveProfileById = {
            calls += it
            chained
        })
        assertEquals(listOf(2L), calls)
        assertNotNull(complete)
        assertEquals(listOf(2L, 2L), complete.chainProfiles.map { it.profileId })
        assertContentEquals(chained.beanBlob, complete.chainProfiles.first().profile!!.beanPayload.toByteArray())
        assertNull(singboxRuntimeFingerprint(prefs, listOf(selected), chain, resolveProfileById = { null }))
        val auto = mutablePreferencesOf(SingboxProbeService.SELECTED_PROFILE_KEY to SingboxEngine.SELECTED_AUTO)
        assertNotNull(
            singboxRuntimeFingerprint(auto, emptyList(), chain, resolveProfileById = { error("Unexpected lookup") }),
        )
    }

    private fun profile(id: Long) = ProxyProfile(
        id = id, groupId = 1L, name = "profile", protocolType = 0, beanBlob = byteArrayOf(1, 2),
    )

    private class MemoryStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> get() = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            state.value = transform(state.value)
            return state.value
        }
    }
}
