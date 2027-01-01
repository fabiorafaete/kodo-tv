package com.m3u.data.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.m3u.core.foundation.architecture.preferences.Settings
import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.dao.PlaylistDao
import com.m3u.data.database.model.Channel
import com.m3u.data.worker.hashedWorkTag
import com.m3u.data.worker.playlistWorkTag
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

@Singleton
internal class ReminderRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: Settings,
    private val channelDao: ChannelDao,
    private val playlistDao: PlaylistDao,
) : ReminderRepository {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    override val reminders: Flow<List<Reminder>> = settings.data
        .map { it[REMINDERS] }
        .distinctUntilChanged()
        .map(::decode)

    override suspend fun remind(channel: Channel, title: String, start: Long, end: Long) {
        val reminder = Reminder(
            title = title,
            start = start,
            end = end,
            channelId = channel.id,
            channelTitle = channel.title.trim(),
            channelTag = channelTag(channel.url),
            playlistTag = playlistWorkTag(channel.playlistUrl),
        )
        edit { it.filterNot { other -> other.key == reminder.key } + reminder }
        schedule(reminder)
    }

    override suspend fun forget(channel: Channel, start: Long) {
        reminders.first().find(channel.url, start)?.let { forget(it) }
    }

    suspend fun forget(reminder: Reminder) {
        alarmManager.cancel(pendingIntent(reminder.key))
        edit { it.filterNot { other -> other.key == reminder.key } }
    }

    /** Without this permission of Android the alarm may be some minutes off. */
    private fun canBeExact(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    override suspend fun restore() {
        edit { all -> all.filter { it.end > now() } }
        reminders.first().forEach(::schedule)
    }

    /** The channel of a reminder, even if a refresh of its playlist gave it another id. */
    suspend fun findChannel(reminder: Reminder): Channel? = withContext(Dispatchers.IO) {
        channelDao.get(reminder.channelId)
            ?.takeIf { channelTag(it.url) == reminder.channelTag }
            ?: playlistDao.getAll()
                .filter { playlistWorkTag(it.url) == reminder.playlistTag }
                .firstNotNullOfOrNull { playlist ->
                    channelDao.getChannelUrls(playlist.url)
                        .find { channelTag(it.url) == reminder.channelTag }
                        ?.let { channelDao.get(it.id) }
                }
    }

    private fun schedule(reminder: Reminder) {
        val at = reminder.remindAt(now())
        val intent = pendingIntent(reminder.key)
        if (canBeExact()) {
            try {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                return
            } catch (_: SecurityException) {
                // The permission was taken away just now.
            }
        }
        // Ten minutes is the narrowest window Android gives, so it closes well before the start.
        alarmManager.setWindow(
            AlarmManager.RTC_WAKEUP,
            (at - WINDOW.inWholeMilliseconds / 2).coerceAtLeast(now()),
            WINDOW.inWholeMilliseconds,
            intent,
        )
    }

    private fun pendingIntent(key: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        // Alarms are told apart by the address, not by the extras.
        Intent(context, ReminderReceiver::class.java).setData(Uri.fromParts(SCHEME, key, null)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private suspend fun edit(change: (List<Reminder>) -> List<Reminder>) {
        settings.edit { saved ->
            saved[REMINDERS] = Json.encodeToString(change(decode(saved[REMINDERS])))
        }
    }

    private fun decode(saved: String?): List<Reminder> =
        saved?.let { runCatching { Json.decodeFromString<List<Reminder>>(it) }.getOrNull() }.orEmpty()

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    companion object {
        private const val SCHEME = "reminder"
        private val REMINDERS = stringPreferencesKey("reminders")
        private val WINDOW = 10.minutes
    }
}

internal fun channelTag(channelUrl: String): String =
    hashedWorkTag(namespace = "channel", value = channelUrl)
