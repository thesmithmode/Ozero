package ru.ozero.app.di

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxChainCrossGroupRefreshTest : SingboxBackupStoreTestFixture() {
    @Test
    fun refreshingOneSubscriptionPreservesOtherGroupAndChainOrderUntilServerReturns() = runBlocking {
        val db = database()
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val chain = db.proxyChainDao()
        val remote = SubscriptionGroup(name = "Remote", subscriptionUrl = "https://fixture.invalid/list")
        val group = remote.copy(id = groups.insert(remote))
        val local = groups.insert(SubscriptionGroup(name = "Local"))
        val localId = profiles.insert(row(local, "Local server"))
        val link = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@a.example:443?security=none&type=tcp#Remote"

        suspend fun refresh(body: String) {
            val client = OkHttpClient.Builder().addInterceptor { request ->
                Response.Builder().request(request.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build()
            RawUpdater(client, groups, profiles, database = db).refresh(group).getOrThrow()
        }

        refresh(link)
        val remoteId = profiles.getByGroupId(group.id).single().id
        chain.replace(listOf(localId, remoteId))
        refresh("vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@b.example:443?security=none&type=tcp#Other")
        assertEquals(listOf(localId, remoteId), chain.getAll().map { it.profileId })
        assertEquals(listOf(null, "Remote"), chain.getEditorStepsFlow().first().map { it.unavailableName })
        assertNull(profiles.getById(remoteId))
        assertEquals("Local server", profiles.getById(localId)?.name)

        refresh(link)
        assertEquals(listOf(localId, remoteId), chain.getAll().map { it.profileId })
        assertEquals(listOf(null, null), chain.getEditorStepsFlow().first().map { it.unavailableName })
        assertEquals(remoteId, profiles.getByGroupId(group.id).single().id)
        assertEquals("Local server", profiles.getById(localId)?.name)
    }
}
