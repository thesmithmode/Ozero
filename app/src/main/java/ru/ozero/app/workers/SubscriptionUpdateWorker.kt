package ru.ozero.app.workers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.SubscriptionRefreshSchedule.FAILURE_RETRY_DELAY_MINUTES
import ru.ozero.singboxsubscription.SubscriptionRefreshSchedule.MIN_UPDATE_DELAY_MINUTES
import ru.ozero.singboxsubscription.isTransientSubscriptionRefreshFailure
import ru.ozero.singboxsubscription.shouldRunSingboxSubscriptionUpdate
import java.util.concurrent.TimeUnit

@HiltWorker
class SubscriptionUpdateWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val rawUpdater: RawUpdater,
    private val groupDao: SubscriptionGroupDao,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val now = System.currentTimeMillis()
        val groups = groupDao.getAllForRefresh().filter { group ->
            group.shouldRunSingboxSubscriptionUpdate(now)
        }
        if (groups.isEmpty()) return Result.success()
        val results = groups.map { group ->
            rawUpdater.refreshIfDue(group)
        }
        return if (
            results.any { result ->
                result.exceptionOrNull()?.let(::isTransientSubscriptionRefreshFailure) == true
            }
        ) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "singbox_subscription_update"
        private const val IMMEDIATE_WORK_NAME = "singbox_subscription_update_immediate"

        fun schedule(workManager: WorkManager) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val immediateRequest = OneTimeWorkRequestBuilder<SubscriptionUpdateWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    FAILURE_RETRY_DELAY_MINUTES,
                    TimeUnit.MINUTES,
                )
                .build()
            val periodicRequest = PeriodicWorkRequestBuilder<SubscriptionUpdateWorker>(
                MIN_UPDATE_DELAY_MINUTES,
                TimeUnit.MINUTES,
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    FAILURE_RETRY_DELAY_MINUTES,
                    TimeUnit.MINUTES,
                )
                .build()
            workManager.enqueueUniqueWork(IMMEDIATE_WORK_NAME, ExistingWorkPolicy.KEEP, immediateRequest)
            workManager.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                periodicRequest,
            )
        }
    }
}
