package ru.ozero.app.workers

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.SQLiteMode
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Isolate this custom-shadow sandbox from native SQLite loading.
@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@Config(sdk = [33], application = Application::class, shadows = [RecordingNotificationManager::class])
class SubscriptionUpdateWorkerNotificationTest {
    @Test
    fun `background success and failure never publish notifications`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        val notification = Notification.Builder(context, "test").build()
        RecordingNotificationManager.events.clear()
        manager.notify(1, notification)
        manager.cancel(1)
        manager.notify("tag", 2, notification)
        manager.cancel("tag", 2)
        assertEquals(
            listOf(
                NotificationEvent("notify", null, 1, notification),
                NotificationEvent("cancel", null, 1, null),
                NotificationEvent("notify:tag", "tag", 2, notification),
                NotificationEvent("cancel:tag", "tag", 2, null),
            ),
            RecordingNotificationManager.events.toList(),
        )
        RecordingNotificationManager.events.clear()

        val db = Room.inMemoryDatabaseBuilder(context, SingboxDatabase::class.java).allowMainThreadQueries().build()
        try {
            val calls = AtomicInteger()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls.incrementAndGet()
                val success = chain.request().url.encodedPath == "/success"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (success) 200 else 500).message(if (success) "OK" else "Error")
                    .body(
                        (
                            if (success) {
                                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@a.example:443?security=none&type=tcp#A"
                            } else {
                                "error"
                            }
                            ).toResponseBody(),
                    ).build()
            }.build()
            val groups = db.subscriptionGroupDao()
            val profiles = db.proxyProfileDao()
            val updater = RawUpdater(client, groups, profiles, database = db)
            val factory = object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = SubscriptionUpdateWorker(appContext, workerParameters, updater, groups)
            }
            fun worker() = TestListenableWorkerBuilder.from(context, SubscriptionUpdateWorker::class.java)
                .setWorkerFactory(factory).build()

            val successId = groups.insert(
                SubscriptionGroup(name = "success", subscriptionUrl = "https://fixture.invalid/success"),
            )
            assertEquals(ListenableWorker.Result.success(), worker().doWork())
            assertEquals(1, calls.get())
            assertEquals(1, profiles.getByGroupId(successId).size)
            assertTrue(RecordingNotificationManager.events.isEmpty())

            groups.insert(SubscriptionGroup(name = "failure", subscriptionUrl = "https://fixture.invalid/failure"))
            assertEquals(ListenableWorker.Result.retry(), worker().doWork())
            assertEquals(2, calls.get())
            assertTrue(RecordingNotificationManager.events.isEmpty())
        } finally {
            db.close()
        }
    }
}

data class NotificationEvent(val action: String, val tag: String?, val id: Int, val notification: Notification?)

@Implements(NotificationManager::class)
class RecordingNotificationManager {
    @Implementation
    fun notify(id: Int, notification: Notification) {
        events.add(NotificationEvent("notify", null, id, notification))
    }

    @Implementation
    fun notify(tag: String?, id: Int, notification: Notification) {
        events.add(NotificationEvent("notify:tag", tag, id, notification))
    }

    @Implementation
    fun cancel(id: Int) {
        events.add(NotificationEvent("cancel", null, id, null))
    }

    @Implementation
    fun cancel(tag: String?, id: Int) {
        events.add(NotificationEvent("cancel:tag", tag, id, null))
    }

    companion object {
        val events: MutableList<NotificationEvent> = Collections.synchronizedList(mutableListOf())
    }
}
