package com.m3u.data.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.m3u.data.repository.series.SeriesRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/** Finds out which series came out last, and whether the ones being followed have a new episode. */
@HiltWorker
class SeriesWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val seriesRepository: SeriesRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val isComplete = seriesRepository.refreshReleases()
        seriesRepository.followSeries()
        return if (isComplete || runAttemptCount >= MAX_RETRIES) Result.success() else Result.retry()
    }

    companion object {
        private const val MAX_RETRIES = 6

        /** Once a day, on a network that costs nothing. */
        fun daily(workManager: WorkManager) {
            workManager.enqueueUniquePeriodicWork(
                "series-daily",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SeriesWorker>(1, TimeUnit.DAYS)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.UNMETERED)
                            .setRequiresBatteryNotLow(true)
                            .build()
                    )
                    .build(),
            )
        }

        /** After a playlist arrives, on the network that brought it. */
        fun now(workManager: WorkManager) {
            workManager.enqueueUniqueWork(
                "series-now",
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SeriesWorker>()
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                    )
                    .build(),
            )
        }
    }
}
