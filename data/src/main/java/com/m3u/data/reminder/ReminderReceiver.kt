package com.m3u.data.reminder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.text.format.DateFormat
import com.m3u.core.foundation.Contracts
import com.m3u.data.R
import com.m3u.data.database.model.Channel
import com.m3u.i18n.R.string
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Date
import javax.inject.Inject
import kotlin.time.Clock

/** Tells the person that something is about to start. */
@AndroidEntryPoint
class ReminderReceiver : BroadcastReceiver() {
    @Inject
    internal lateinit var repository: ReminderRepositoryImpl

    @Inject
    lateinit var notificationManager: NotificationManager

    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.data?.schemeSpecificPart ?: return
        async {
            // Whoever gave up on it in the last moment is not told.
            val reminder = repository.reminders.first().find { it.key == key } ?: return@async
            if (reminder.end > Clock.System.now().toEpochMilliseconds()) {
                notify(context, reminder, repository.findChannel(reminder))
            }
            repository.forget(reminder)
        }
    }

    private fun notify(context: Context, reminder: Reminder, channel: Channel?) {
        createChannel(context)
        val now = Clock.System.now().toEpochMilliseconds()
        val time = DateFormat.getTimeFormat(context).format(Date(reminder.start))
        val text = context.getString(
            if (reminder.start > now) string.data_reminder_starts_at else string.data_reminder_started_at,
            time,
            reminder.channelTitle,
        )
        val open = channel?.let { watchIntent(context, it) }
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pendingIntent = open?.let {
            PendingIntent.getActivity(
                context,
                reminder.key.hashCode(),
                it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.baseline_notifications_none_24)
            .setContentTitle(reminder.title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            // After the end it would only be in the way.
            .setTimeoutAfter(reminder.end - now)
        if (channel != null) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.round_tv_24),
                    context.getString(string.ui_action_play),
                    pendingIntent,
                ).build()
            )
        }
        notificationManager.notify(reminder.key, NOTIFICATION_ID, builder.build())
    }

    private fun watchIntent(context: Context, channel: Channel): Intent = Intent(Intent.ACTION_VIEW)
        .setComponent(ComponentName(context.packageName, Contracts.PLAYER_ACTIVITY))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra(Contracts.PLAYER_SHORTCUT_CHANNEL_ID, channel.id)

    private fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(string.data_worker_programme_reminder_notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        )
        channel.description = context.getString(
            string.data_worker_programme_reminder_notification_channel_description
        )
        channel.setSound(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        notificationManager.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "programme_reminder_channel"
        const val NOTIFICATION_ID = 1
    }
}

/** Sets the alarms again after Android forgot them, or once it lets them be exact. */
@AndroidEntryPoint
class ReminderRestoreReceiver : BroadcastReceiver() {
    @Inject
    lateinit var repository: ReminderRepository

    override fun onReceive(context: Context, intent: Intent) {
        async { repository.restore() }
    }
}

private fun BroadcastReceiver.async(block: suspend () -> Unit) {
    val result = goAsync()
    CoroutineScope(Dispatchers.Default).launch {
        try {
            block()
        } finally {
            result.finish()
        }
    }
}
