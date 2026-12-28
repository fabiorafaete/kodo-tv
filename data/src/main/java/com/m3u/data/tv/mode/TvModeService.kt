package com.m3u.data.tv.mode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.m3u.data.R
import com.m3u.i18n.R.string
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Keeps the phone serving the TV with the screen off, and only while TV mode is on. */
@AndroidEntryPoint
class TvModeService : Service() {
    @Inject
    lateinit var tvMode: TvModeManager

    @Inject
    lateinit var wifiManager: WifiManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KodoTV:tv-mode")
            .apply {
                setReferenceCounted(false)
                @Suppress("WakelockTimeout") // Released with the service, which stops itself when idle.
                acquire()
            }
        wifiLock = wifiManager.createWifiLock(wifiMode(), "KodoTV:tv-mode").apply {
            setReferenceCounted(false)
            acquire()
        }
        scope.launch {
            tvMode.session.first { it == null }
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) tvMode.stop()
        // The session lives in memory: after the process dies there is nothing to resume.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.release()
        wifiLock?.release()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun wifiMode(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
    } else {
        WifiManager.WIFI_MODE_FULL_HIGH_PERF
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(string.data_tv_mode_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        val stop = PendingIntent.getService(
            this,
            0,
            Intent(this, TvModeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.round_tv_24)
            .setContentTitle(getString(string.data_tv_mode_notification_title))
            .setContentText(getString(string.data_tv_mode_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(null, getString(string.data_tv_mode_stop), stop).build()
            )
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "tv-mode"
        const val NOTIFICATION_ID = 8765
        const val ACTION_STOP = "com.m3u.data.tv.mode.STOP"
    }
}
