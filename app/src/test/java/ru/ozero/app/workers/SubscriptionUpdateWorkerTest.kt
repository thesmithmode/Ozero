package ru.ozero.app.workers

import android.app.Application
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.isTransientSubscriptionRefreshFailure
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SubscriptionUpdateWorkerTest {

    @Test
    fun `worker retry classification accepts transient network failures only`() {
        assertTrue(isTransientSubscriptionRefreshFailure(SocketTimeoutException("timeout")))
        assertTrue(isTransientSubscriptionRefreshFailure(IOException("connection reset")))
        assertFalse(isTransientSubscriptionRefreshFailure(IllegalArgumentException("unsupported")))
    }

    @Test
    fun `auto update predicate skips local manual groups without subscription url`() {
        val due = 24L * 60 * 60 * 1000
        val group = SubscriptionGroup(
            name = "Manual",
            subscriptionUrl = "",
            autoUpdate = true,
            lastUpdated = 0,
        )

        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now = due))
    }

    @Test
    fun `auto update predicate accepts due remote subscription`() {
        val due = 24L * 60 * 60 * 1000
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            lastUpdated = 0,
        )

        assertTrue(group.shouldRunSingboxSubscriptionUpdate(now = due))
    }

    @Test
    fun `auto update predicate uses individual delay`() {
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            autoUpdateDelay = 60,
            lastUpdated = 1L,
            lastAttemptAt = 1L,
        )

        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now = TimeUnit.MINUTES.toMillis(59)))
        // Timestamps are milliseconds and lastUpdated is 1, so at exactly 60 minutes
        // the interval has not quite elapsed.
        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now = TimeUnit.MINUTES.toMillis(60)))
        assertTrue(group.shouldRunSingboxSubscriptionUpdate(now = TimeUnit.MINUTES.toMillis(60) + 1))
    }

    @Test
    fun `auto update predicate treats future timestamps as elapsed after clock rollback`() {
        val now = TimeUnit.HOURS.toMillis(1)
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            lastUpdated = now + TimeUnit.DAYS.toMillis(1),
            lastAttemptAt = now + TimeUnit.DAYS.toMillis(1),
        )

        assertTrue(group.shouldRunSingboxSubscriptionUpdate(now))
    }

    @Test
    fun `auto update interval clamps unsafe values`() {
        val tooShort = SubscriptionGroup(name = "Short", autoUpdateDelay = Int.MIN_VALUE)
        val tooLong = SubscriptionGroup(name = "Long", autoUpdateDelay = Int.MAX_VALUE)

        assertEquals(
            TimeUnit.MINUTES.toMillis(SubscriptionUpdateWorker.MIN_UPDATE_DELAY_MINUTES),
            tooShort.singboxSubscriptionUpdateIntervalMs(),
        )
        assertEquals(
            TimeUnit.MINUTES.toMillis(SubscriptionUpdateWorker.MAX_UPDATE_DELAY_MINUTES),
            tooLong.singboxSubscriptionUpdateIntervalMs(),
        )
    }

    @Test
    fun `failed refresh is throttled until retry delay elapses`() {
        val now = TimeUnit.HOURS.toMillis(1)
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            lastAttemptAt = now - TimeUnit.MINUTES.toMillis(14),
        )

        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now))
        assertTrue(
            group.shouldRunSingboxSubscriptionUpdate(
                now + TimeUnit.MINUTES.toMillis(1),
            ),
        )
    }

    @Test
    fun `schedule enqueues constrained immediate and periodic requests with retry backoff`() {
        val workManager = mockk<WorkManager>(relaxed = true)
        val immediate = slot<OneTimeWorkRequest>()
        val periodic = slot<PeriodicWorkRequest>()

        SubscriptionUpdateWorker.schedule(workManager)

        verify(exactly = 1) {
            workManager.enqueueUniqueWork(
                "singbox_subscription_update_immediate",
                ExistingWorkPolicy.KEEP,
                capture(immediate),
            )
        }
        verify(exactly = 1) {
            workManager.enqueueUniquePeriodicWork(
                "singbox_subscription_update",
                ExistingPeriodicWorkPolicy.UPDATE,
                capture(periodic),
            )
        }
        assertEquals(NetworkType.CONNECTED, immediate.captured.workSpec.constraints.requiredNetworkType)
        assertEquals(NetworkType.CONNECTED, periodic.captured.workSpec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, immediate.captured.workSpec.backoffPolicy)
        assertEquals(BackoffPolicy.EXPONENTIAL, periodic.captured.workSpec.backoffPolicy)
        assertEquals(
            TimeUnit.MINUTES.toMillis(SubscriptionUpdateWorker.FAILURE_RETRY_DELAY_MINUTES),
            immediate.captured.workSpec.backoffDelayDuration,
        )
        assertEquals(
            TimeUnit.MINUTES.toMillis(SubscriptionUpdateWorker.FAILURE_RETRY_DELAY_MINUTES),
            periodic.captured.workSpec.backoffDelayDuration,
        )
        assertEquals(
            TimeUnit.MINUTES.toMillis(SubscriptionUpdateWorker.MIN_UPDATE_DELAY_MINUTES),
            periodic.captured.workSpec.intervalDuration,
        )
    }

    @Test
    fun `doWork skips groups that are disabled manual recent or throttled`() = runTest {
        val now = System.currentTimeMillis()
        val groups = listOf(
            SubscriptionGroup(name = "disabled", subscriptionUrl = "https://example.com/a", autoUpdate = false),
            SubscriptionGroup(name = "manual"),
            SubscriptionGroup(name = "recent", subscriptionUrl = "https://example.com/b", lastUpdated = now),
            SubscriptionGroup(
                name = "throttled",
                subscriptionUrl = "https://example.com/c",
                lastAttemptAt = now - TimeUnit.MINUTES.toMillis(1),
            ),
        )
        val dao = mockk<SubscriptionGroupDao>()
        val updater = mockk<RawUpdater>()
        coEvery { dao.getAll() } returns groups

        val result = worker(dao, updater).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { updater.refresh(any()) }
    }

    @Test
    fun `doWork refreshes only due subscriptions and retries transient failures`() = runTest {
        val due = listOf(
            SubscriptionGroup(name = "first", subscriptionUrl = "https://example.com/a"),
            SubscriptionGroup(name = "second", subscriptionUrl = "https://example.com/b"),
        )
        val dao = mockk<SubscriptionGroupDao>()
        val updater = mockk<RawUpdater>()
        coEvery { dao.getAll() } returns due
        coEvery { updater.refresh(due[0]) } returns Result.success(2)
        coEvery { updater.refresh(due[1]) } returns Result.failure(IOException("connection reset"))

        val result = worker(dao, updater).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        coVerify(exactly = 1) { updater.refresh(due[0]) }
        coVerify(exactly = 1) { updater.refresh(due[1]) }
    }

    @Test
    fun `doWork does not retry permanent refresh failures`() = runTest {
        val due = SubscriptionGroup(name = "invalid", subscriptionUrl = "https://example.com/a")
        val dao = mockk<SubscriptionGroupDao>()
        val updater = mockk<RawUpdater>()
        coEvery { dao.getAll() } returns listOf(due)
        coEvery { updater.refresh(due) } returns Result.failure(IllegalArgumentException("invalid payload"))

        val result = worker(dao, updater).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { updater.refresh(due) }
    }

    private fun worker(dao: SubscriptionGroupDao, updater: RawUpdater): SubscriptionUpdateWorker {
        val appContext = RuntimeEnvironment.getApplication()
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = SubscriptionUpdateWorker(appContext, workerParameters, updater, dao)
        }
        return TestListenableWorkerBuilder
            .from(appContext, SubscriptionUpdateWorker::class.java)
            .setWorkerFactory(factory)
            .build()
    }
}
