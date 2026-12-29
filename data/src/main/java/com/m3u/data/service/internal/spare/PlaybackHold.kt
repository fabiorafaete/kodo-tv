package com.m3u.data.service.internal.spare

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.PowerManager
import androidx.core.content.ContextCompat

/**
 * What the main player does around the sound by itself: gives way to calls and other apps, stops when
 * the headphones are pulled out and keeps the phone awake while it plays with the screen off.
 */
internal class PlaybackHold(
    private val context: Context,
    handler: Handler,
    private val asksForFocus: Boolean,
    private val onInterrupted: () -> Unit,
    private val onResumed: () -> Unit,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var isHeld = false
    private var hasFocus = false
    private var willResume = false

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        )
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    hasFocus = false
                    onInterrupted()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    hasFocus = false
                    onInterrupted()
                    willResume = true
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasFocus = true
                    if (willResume) {
                        willResume = false
                        onResumed()
                    }
                }
            }
        }, handler)
        .build()

    private val headphones = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onInterrupted()
    }

    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KodoTV:spare")
        .apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")
    private val wifiLock = context.applicationContext.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "KodoTV:spare")
        .apply { setReferenceCounted(false) }

    /** @return whether the sound may play now; a call in progress says no. */
    fun hold(): Boolean {
        willResume = false
        // Kept while it lasts: with the screen off, Android would not give it a second time.
        if (asksForFocus && !hasFocus) {
            hasFocus = audioManager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!hasFocus) return false
        }
        if (isHeld) return true
        isHeld = true
        ContextCompat.registerReceiver(
            context,
            headphones,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        wakeLock.acquire(MAX_AWAKE_MILLIS)
        wifiLock.acquire()
        return true
    }

    /** Paused: the phone may sleep, and the sound comes back if it was somebody else who paused it. */
    fun pause() {
        if (!isHeld) return
        isHeld = false
        context.unregisterReceiver(headphones)
        wakeLock.release()
        wifiLock.release()
    }

    fun release() {
        pause()
        willResume = false
        hasFocus = false
        audioManager.abandonAudioFocusRequest(focus)
    }

    private companion object {
        const val MAX_AWAKE_MILLIS = 12 * 60 * 60 * 1000L
    }
}
