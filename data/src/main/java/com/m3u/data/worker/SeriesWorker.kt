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
import androidx.work.workDataOf
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.series.SeriesRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * Finds out which films and series came out last, and whether the ones being followed have a new episode. Once
 * a day it brings the new films and series before that.
 */
@HiltWorker
class SeriesWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val seriesRepository: SeriesRepository,
    private val playlistRepository: PlaylistRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // The lists are large, so a panel that is down does not make them all come again many times.
        val hasTitles = !inputData.getBoolean(WITH_TITLES, false) || runAttemptCount >= MAX_TITLE_RETRIES ||
            playlistRepository.refreshTitles()
        val hasReleases = seriesRepository.refreshReleases()
        seriesRepository.followSeries()
        return if (hasTitles && hasReleases || runAttemptCount >= MAX_RETRIES) Result.success() else Result.retry()
    }

    companion object {
        private const val MAX_RETRIES = 6
        private const val MAX_TITLE_RETRIES = 3
        private const val WITH_TITLES = "with-titles"

        /** Once a day, on a network that costs nothing. */
        fun daily(workManager: WorkManager) {
            workManager.enqueueUniquePeriodicWork(
                "series-daily",
                // Also changes the one left by an older version, without starting its day again.
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<SeriesWorker>(1, TimeUnit.DAYS)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.UNMETERED)
                            .setRequiresBatteryNotLow(true)
                            .build()
                    )
                    .setInputData(workDataOf(WITH_TITLES to true))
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
