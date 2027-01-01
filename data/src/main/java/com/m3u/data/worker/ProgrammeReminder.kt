package com.m3u.data.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.graphics.drawable.toBitmapOrNull
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.m3u.data.R
import com.m3u.data.repository.media.MediaRepository
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.i18n.R.string
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.atomic.AtomicInteger

/** Only for reminders set before 1.0.8: new ones are in [com.m3u.data.reminder.ReminderRepository]. */
@HiltWorker
class ProgrammeReminder @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val programmeRepository: ProgrammeRepository,
    private val notificationManager: NotificationManager,
    private val mediaRepository: MediaRepository
) : CoroutineWorker(context, params) {
    private val programmeId = inputData.getInt(PROGRAMME_ID, -1)
    private val notificationId: Int by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ATOMIC_NOTIFICATION_ID.incrementAndGet()
    }

    override suspend fun doWork(): Result {
        createChannel()
        if (programmeId == -1) {
            return Result.failure()
        }
        val programme = programmeRepository.getById(programmeId) ?: return Result.failure()
        val drawable = mediaRepository.loadDrawable(programme.icon.orEmpty())
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(programme.title)
            .setContentText(programme.description)
            .setSmallIcon(R.drawable.baseline_notifications_none_24)
        if (drawable != null) {
            builder.setLargeIcon(drawable.toBitmapOrNull())
        }
        notificationManager.notify(
            notificationId,
            builder.build()
        )
        return Result.success()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(string.data_worker_programme_reminder_notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        )
        channel.description = context.getString(
            string.data_worker_programme_reminder_notification_channel_description
        )
        channel.setSound(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        )
        notificationManager.createNotificationChannel(channel)
    }


    companion object {
        private const val CHANNEL_ID = "reminder_channel"
        private const val PROGRAMME_ID = "programme_id"
        private val ATOMIC_NOTIFICATION_ID = AtomicInteger()
    }
}
