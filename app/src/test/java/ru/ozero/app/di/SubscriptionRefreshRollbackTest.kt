package ru.ozero.app.di

import android.app.Application
import androidx.room.Room
import java.util.UUID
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SubscriptionRefreshRollbackTest {
    @Test
    fun failedMetadataWriteRollsBackRefreshAfterDatabaseReopen() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "subscription-refresh-${UUID.randomUUID()}"
        fun open() = Room.databaseBuilder(context, SingboxDatabase::class.java, name).allowMainThreadQueries().build()
        var body = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@a.example:443?security=none&type=tcp#A"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val db = open()
        try {
            val groups = db.subscriptionGroupDao()
            val profiles = db.proxyProfileDao()
            val group = SubscriptionGroup(name = "Remote", subscriptionUrl = "https://fixture.invalid/list")
                .let { it.copy(id = groups.insert(it)) }
            val updater = RawUpdater(client, groups, profiles, database = db)
            assertEquals(1, updater.refresh(group).getOrThrow())
            val before = requireNotNull(groups.getById(group.id))
            val oldProfiles = profiles.getByGroupId(group.id)
            assertEquals(1, oldProfiles.size)
            db.proxyChainDao().replace(listOf(oldProfiles.single().id))
            val oldChain = db.proxyChainDao().getAll()
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_refresh BEFORE UPDATE OF lastUpdated ON subscription_groups " +
                    "BEGIN SELECT RAISE(ABORT, 'metadata write failed'); END",
            )
            body = "vless://bbbbbbbb-2222-2222-2222-bbbbbbbbbbbb@b.example:443?security=none&type=tcp#B"
            val failure = updater.refresh(before).exceptionOrNull()
            assertTrue(failure?.message?.contains("metadata write failed") == true)
            db.close()
            val reopened = open()
            try {
                val after = requireNotNull(reopened.subscriptionGroupDao().getById(group.id))
                assertEquals(before.refreshGeneration + 1, after.refreshGeneration)
                assertEquals(
                    before.copy(refreshGeneration = after.refreshGeneration, lastAttemptAt = after.lastAttemptAt),
                    after,
                )
                assertEquals(oldProfiles, reopened.proxyProfileDao().getByGroupId(group.id))
                assertEquals(oldChain, reopened.proxyChainDao().getAll())
            } finally {
                reopened.close()
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
