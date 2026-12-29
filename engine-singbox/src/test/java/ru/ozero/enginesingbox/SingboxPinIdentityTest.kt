package ru.ozero.enginesingbox

import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxPinIdentityTest : SingboxEngineSelectionFixture() {
    @Test
    fun `a missing pin blocks cached startup until its endpoint returns with the chain intact`() = runTest {
        val pinned = makeProfile(42L, 1L, "server.example", 443)
        val wrapper = makeProfile(43L, 1L, "wrapper.example", 443)
        val prefs = mutablePreferencesOf(
            selectedProfileKey to pinned.id,
            beanKey to pinned.beanBlob,
            SINGBOX_PINNED_PROFILE_KEY to pinned.id,
            SINGBOX_PIN_IDENTITY_KEY to assertNotNull(pinned.singboxPinIdentity()),
        )
        val rows = mutableMapOf(wrapper.id to wrapper)
        val dao = object : ProxyProfileDao by fakeProfileDao(emptyMap()) {
            override suspend fun getById(id: Long): ProxyProfile? = rows[id]
        }
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = fakeDataStore(prefs),
            profileDao = dao,
            proxyChainDao = fakeProxyChainDao(listOf(wrapper.id)),
        )

        assertNull(engine.buildManualConfigAwaitingStorage(null))
        val restored = makeProfile(pinned.id, pinned.groupId, "SERVER.example", 443)
        rows[pinned.id] = restored
        val config = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
        assertEquals(pinned.id, config.profileId)
        assertContentEquals(restored.beanBlob, config.beanBlob)
        assertEquals(listOf(wrapper.id), config.chainProfileIds)
        assertContentEquals(wrapper.beanBlob, config.chainBeanBlobs.single())
    }

    @Test
    fun `legacy pins require an existing row with the pinned id`() {
        val profile = makeProfile(42L, 1L, "server.example", 443)
        val prefs = mutablePreferencesOf()
        assertFalse(prefs.matchesSingboxPin(profile))
        prefs[SINGBOX_PINNED_PROFILE_KEY] = profile.id
        assertFalse(prefs.matchesSingboxPin(null))
        assertFalse(prefs.matchesSingboxPin(profile.copy(id = 43L)))
        assertTrue(prefs.matchesSingboxPin(profile))
    }

    @Test
    fun `pin survives a display rename and host case change but rejects moved or unreadable endpoints`() {
        val original = makeProfile(42L, 1L, "server.example", 443)
        val prefs = mutablePreferencesOf(
            SINGBOX_PINNED_PROFILE_KEY to original.id,
            SINGBOX_PIN_IDENTITY_KEY to assertNotNull(original.singboxPinIdentity()),
        )
        val refreshed = makeProfile(42L, 1L, "SERVER.example", 443).copy(name = "Renamed")
        assertTrue(prefs.matchesSingboxPin(refreshed))
        assertFalse(prefs.matchesSingboxPin(refreshed.copy(groupId = 2L)))
        assertFalse(prefs.matchesSingboxPin(makeProfile(42L, 1L, "server.example", 8443)))
        val corrupted = original.copy(beanBlob = byteArrayOf())
        assertNull(corrupted.singboxPinIdentity())
        assertFalse(prefs.matchesSingboxPin(corrupted))
    }
}
