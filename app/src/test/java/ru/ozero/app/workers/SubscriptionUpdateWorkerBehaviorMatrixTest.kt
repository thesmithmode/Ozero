package ru.ozero.app.workers

import android.app.Application
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SubscriptionUpdateWorkerBehaviorMatrixTest {

    @Test
    fun `refresh result matrix retries only transient failures`() = runTest {
        val cases = listOf(
            RefreshCase("successful refresh", null, retry = false),
            RefreshCase("socket timeout", SocketTimeoutException("timed out"), retry = true),
            RefreshCase("connection reset", IOException("reset"), retry = true),
            RefreshCase("invalid subscription", IllegalArgumentException("invalid"), retry = false),
            RefreshCase("certificate rejected", SSLHandshakeException("untrusted"), retry = false),
        )

        cases.forEach { case ->
            val group = dueGroup(case.name)
            val dao = mockk<SubscriptionGroupDao>()
            val updater = mockk<RawUpdater>()
            coEvery { dao.getAllForRefresh() } returns listOf(group)
            val refreshResult: Result<Int> = if (case.failure == null) {
                Result.success(1)
            } else {
                Result.failure(case.failure)
            }
            coEvery { updater.refreshIfDue(group) } returns refreshResult

            val result = worker(dao, updater).doWork()

            assertEquals(
                if (case.retry) ListenableWorker.Result.retry() else ListenableWorker.Result.success(),
                result,
                case.name,
            )
            coVerify(exactly = 1) { updater.refreshIfDue(group) }
        }
    }

    @Test
    fun `mixed refresh batch attempts every due group and retries when any result is transient`() = runTest {
        val groups = listOf(dueGroup("permanent"), dueGroup("transient"), dueGroup("success"))
        val dao = mockk<SubscriptionGroupDao>()
        val updater = mockk<RawUpdater>()
        coEvery { dao.getAllForRefresh() } returns groups
        coEvery { updater.refreshIfDue(groups[0]) } returns Result.failure(IllegalArgumentException("bad payload"))
        coEvery { updater.refreshIfDue(groups[1]) } returns Result.failure(IOException("connection reset"))
        coEvery { updater.refreshIfDue(groups[2]) } returns Result.success(4)

        val result = worker(dao, updater).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        groups.forEach { group -> coVerify(exactly = 1) { updater.refreshIfDue(group) } }
    }

    @Test
    fun `empty and not due work return success without refreshing`() = runTest {
        val cases = listOf(
            emptyList<SubscriptionGroup>(),
            listOf(dueGroup("disabled").copy(autoUpdate = false)),
            listOf(dueGroup("manual").copy(subscriptionUrl = "  ")),
        )

        cases.forEach { groups ->
            val dao = mockk<SubscriptionGroupDao>()
            val updater = mockk<RawUpdater>()
            coEvery { dao.getAllForRefresh() } returns groups

            val result = worker(dao, updater).doWork()

            assertEquals(ListenableWorker.Result.success(), result)
            coVerify(exactly = 0) { updater.refreshIfDue(any()) }
        }
    }

    @Test
    fun `cancellation from group storage propagates and skips refresh`() = runTest {
        val dao = mockk<SubscriptionGroupDao>()
        val updater = mockk<RawUpdater>()
        coEvery { dao.getAllForRefresh() } throws CancellationException("worker stopped")

        assertFailsWith<CancellationException> { worker(dao, updater).doWork() }

        coVerify(exactly = 0) { updater.refreshIfDue(any()) }
    }

    @Test
    fun `cancellation from a refresh propagates and stops later refreshes`() = runTest {
        val groups = listOf(dueGroup("cancel"), dueGroup("must-not-run"))
        val dao = mockk<SubscriptionGroupDao>()
        val updater = mockk<RawUpdater>()
        coEvery { dao.getAllForRefresh() } returns groups
        coEvery { updater.refreshIfDue(groups[0]) } throws CancellationException("worker stopped")

        assertFailsWith<CancellationException> { worker(dao, updater).doWork() }

        coVerify(exactly = 1) { updater.refreshIfDue(groups[0]) }
        coVerify(exactly = 0) { updater.refreshIfDue(groups[1]) }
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

    private fun dueGroup(name: String) = SubscriptionGroup(
        name = name,
        subscriptionUrl = "https://example.test/$name",
    )

    private data class RefreshCase(
        val name: String,
        val failure: Throwable?,
        val retry: Boolean,
    )
}
