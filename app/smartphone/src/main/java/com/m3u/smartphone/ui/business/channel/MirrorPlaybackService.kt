package com.m3u.smartphone.ui.business.channel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.m3u.i18n.R.string
import com.m3u.data.R as DataR

/** Tells Android that the video goes on on a mirrored TV even with the phone's screen off. */
class MirrorPlaybackService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIFICATION_ID,
            notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        // The player lives in memory: after the process dies there is nothing to resume.
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(string.feat_channel_mirror_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(DataR.drawable.round_tv_24)
            .setContentTitle(getString(string.feat_channel_mirror_title))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "mirror"
        private const val NOTIFICATION_ID = 8766

        fun start(context: Context) {
            // Refused when the app is no longer in front; the video itself does not depend on it.
            runCatching {
                context.startForegroundService(Intent(context, MirrorPlaybackService::class.java))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MirrorPlaybackService::class.java))
        }
    }
}
