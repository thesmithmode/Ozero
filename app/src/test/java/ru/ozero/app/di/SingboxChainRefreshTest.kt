package ru.ozero.app.di

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxChainRefreshTest : SingboxBackupStoreTestFixture() {
    private val db = database()
    private val groups = db.subscriptionGroupDao()
    private val chain = db.proxyChainDao()
    private val cipher = object : ProfileBlobCipher {
        private var nonce = 0
        override fun encrypt(bytes: ByteArray) = byteArrayOf((++nonce).toByte()) + bytes.reversedArray()
        override fun decrypt(bytes: ByteArray) = bytes.copyOfRange(1, bytes.size).reversedArray()
    }
    private val profiles = ProtectedProxyProfileDao(db.proxyProfileDao(), cipher)
    private val a = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@a.example:443?security=none&type=tcp#A"
    private val b = "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@b.example:443?security=none&type=tcp#B"

    @Test
    fun addingRemovedProfileAfterRefreshKeepsExistingChain() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val (first, removed) = profiles.getByGroupId(group.id)
        chain.addIfCurrent(first, profiles)
        assertEquals(listOf(first.id), chain.getAll().map { it.profileId })

        refresh(group, a)
        assertNull(profiles.getById(removed.id))
        chain.addIfCurrent(removed, profiles)
        assertEquals(listOf(first.id), chain.getAll().map { it.profileId })
    }

    @Test
    fun addingChangedProfileRequiresCurrentIdentityAndDoesNotDuplicate() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val (first, stale) = profiles.getByGroupId(group.id)
        chain.addIfCurrent(first, profiles)

        refresh(group, a, b.replace("type=tcp", "type=ws&path=/alternate"))
        val current = requireNotNull(profiles.getById(stale.id))
        assertFalse(stale.beanBlob.contentEquals(current.beanBlob))
        chain.addIfCurrent(stale, profiles)
        assertEquals(listOf(first.id), chain.getAll().map { it.profileId })

        chain.addIfCurrent(current, profiles)
        chain.addIfCurrent(current, profiles)
        assertEquals(listOf(first.id, current.id), chain.getAll().map { it.profileId })
    }

    @Test
    fun missingStepBlocksTheOriginalRouteUntilItsExactServerReturns() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val (first, second) = profiles.getByGroupId(group.id)
        chain.replace(listOf(first.id, second.id))
        val original = chain.getAll()
        profiles.updateProbeResult(second.id, 12, "previous probe", 42)

        repeat(2) { refresh(group, a) }
        assertEquals(original, chain.getAll())
        assertEquals(listOf(null, "B"), chain.getEditorStepsFlow().first().map { it.unavailableName })
        assertNull(profiles.getById(second.id))
        assertNull(profiles.getByIdFlow(second.id).first())
        assertEquals(1, profiles.countByGroupId(group.id))
        assertEquals(1, groups.getById(group.id)?.lastServerCount)
        val visible = listOf(first.id)
        assertEquals(visible, profiles.getAllFlow().first().map { it.id })
        assertEquals(visible, profiles.getAllLimitedFlow(2).first().map { it.id })
        assertEquals(visible, profiles.getByGroupIdFlow(group.id).first().map { it.id })
        assertEquals(visible, profiles.getByGroupIdLimitedFlow(group.id, 2).first().map { it.id })
        assertEquals(visible, profiles.getByGroupIdLimited(group.id, 2).map { it.id })
        assertEquals(visible, profiles.getAutoCandidatesFlow(2).first().map { it.id })
        assertEquals(visible, profiles.getAutoCandidatesByGroupId(group.id, 2).map { it.id })
        val backup = SingboxBackupStore(db, Prefs(), context, profiles)
        assertTrue(runCatching { backup.export() }.exceptionOrNull() is IllegalArgumentException)

        refresh(group, a, b.replace("2222-2222", "3333-3333"))
        assertNull(profiles.getById(second.id))
        assertNotEquals(second.id, profiles.getByGroupId(group.id).last().id)
        refresh(group, b.replace("#B", "#Renamed"), a)
        assertEquals(original, chain.getAll())
        assertTrue(chain.getEditorStepsFlow().first().all { it.unavailableName == null })
        assertEquals(listOf(second.id, first.id), profiles.getByGroupId(group.id).map { it.id })
        val restored = requireNotNull(profiles.getById(second.id))
        assertEquals("Renamed", restored.name)
        assertEquals(-1, restored.latencyMs)
        assertNull(restored.probeError)
        assertTrue(backup.export() != null)
    }

    @Test
    fun directTransportChangeCannotReuseAChainStepOrItsProbeResults() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val (first, second) = profiles.getByGroupId(group.id)
        chain.replace(listOf(first.id, second.id))
        val original = chain.getAll()
        profiles.updateProbeResult(second.id, 12, "previous probe", 42)

        refresh(group, a, b.replace("type=tcp", "type=ws&path=/alternate"))
        assertEquals(original, chain.getAll())
        assertNull(profiles.getById(second.id))
        assertEquals(listOf(null, "B"), chain.getEditorStepsFlow().first().map { it.unavailableName })
        val alternate = profiles.getByGroupId(group.id).last()
        assertNotEquals(second.id, alternate.id)
        assertEquals(-1, alternate.latencyMs)
        assertNull(alternate.probeError)
        assertEquals(0L, alternate.lastProbeAt)
        val candidates = profiles.getAutoCandidatesByGroupId(group.id, 2)
        assertEquals(listOf(first.id, alternate.id), candidates.map { it.id })

        refresh(group, a, b)
        assertEquals(original, chain.getAll())
        assertEquals(second, profiles.getById(second.id))
        assertNull(profiles.getById(alternate.id))
        assertEquals(2, profiles.countByGroupId(group.id))
    }

    @Test
    fun unselectedTransportChangeKeepsRegularSubscriptionMatching() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val (first, second) = profiles.getByGroupId(group.id)
        chain.replace(listOf(first.id))

        refresh(group, a, b.replace("type=tcp", "type=ws&path=/alternate"))
        assertEquals(first, profiles.getById(first.id))
        val alternate = requireNotNull(profiles.getById(second.id))
        assertFalse(second.beanBlob.contentEquals(alternate.beanBlob))
        assertEquals(listOf(first.id), chain.getAll().map { it.profileId })
    }

    @Test
    fun returningStepWinsOverARecentProfileWithTheSameAddressAndDifferentTransport() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val second = profiles.getByGroupId(group.id).last()
        chain.replace(listOf(second.id))
        refresh(group, a)
        refresh(group, a, b.replace("type=tcp", "type=ws&path=/alternate"))
        assertNull(profiles.getById(second.id))
        val alternate = profiles.getByGroupId(group.id).last()
        profiles.updateProbeResult(alternate.id, 51, null, 65)
        refresh(group, a, b)
        assertEquals(listOf(second.id), chain.getAll().map { it.profileId })
        assertEquals(second, profiles.getById(second.id))
        assertNull(profiles.getById(alternate.id))
        assertEquals(2, profiles.countByGroupId(group.id))
    }

    @Test
    fun unsafeDisplayNameIsDiscardedAndLateProbeCannotRewriteTheMissingStep() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val second = profiles.getByGroupId(group.id).last()
        profiles.update(second.copy(name = b))
        chain.replace(listOf(second.id))
        refresh(group, a)
        profiles.updateProbeResult(second.id, 12, "late error", 42)
        assertEquals("", chain.getEditorStepsFlow().first().single().unavailableName)
        val missing = profiles.getChainMembersForRefresh(group.id).single()
        assertNull(missing.probeError)
        assertEquals(-1, missing.latencyMs)
        chain.clear()
        assertFalse(second.id in profiles.getIdsByGroupId(group.id))
    }

    @Test
    fun passwordRepeatedInADisplayLabelIsNotRetained() = runBlocking {
        val group = subscription()
        val id = profiles.insert(row(group.id, "Berlin synthetic-fixture"))
        chain.replace(listOf(id))
        refresh(group, a)
        assertEquals("", chain.getEditorStepsFlow().first().single().unavailableName)
    }

    @Test
    fun explicitEditReleasesMissingStepAndReturningServerDoesNotRejoin() = runBlocking {
        val group = subscription()
        refresh(group, a, b)
        val (first, second) = profiles.getByGroupId(group.id)
        chain.replace(listOf(second.id))
        refresh(group, a)
        assertEquals(listOf(second.id), chain.getAll().map { it.profileId })
        db.openHelper.readableDatabase.query(
            "SELECT name, beanBlob, probeError FROM proxy_profiles WHERE id = ${second.id}",
        ).use { row ->
            assertTrue(row.moveToFirst())
            assertEquals("B", row.getString(0))
            val stored = ProfileBlobStorage(cipher).open(row.getBlob(1))
            assertFalse(stored.contentEquals(second.beanBlob))
            assertEquals(32, stored.size)
            assertTrue(row.isNull(2))
        }
        chain.replace(listOf(first.id))
        assertFalse(second.id in profiles.getIdsByGroupId(group.id))
        refresh(group, a, b)
        assertEquals(listOf(first.id), chain.getAll().map { it.profileId })
        assertNotEquals(second.id, profiles.getByGroupId(group.id).last().id)
    }

    private suspend fun subscription(): SubscriptionGroup {
        val group = SubscriptionGroup(name = "Remote", subscriptionUrl = "https://fixture.invalid/list")
        return group.copy(id = groups.insert(group))
    }

    private suspend fun refresh(group: SubscriptionGroup, vararg links: String) {
        val client = OkHttpClient.Builder().addInterceptor { request ->
            Response.Builder().request(request.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(links.joinToString("\n").toResponseBody()).build()
        }.build()
        val updater = RawUpdater(client, groups, profiles, database = db)
        assertEquals(links.size, updater.refresh(group).getOrThrow())
    }
}
