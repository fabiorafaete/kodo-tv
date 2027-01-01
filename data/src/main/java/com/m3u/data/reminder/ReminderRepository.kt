package com.m3u.data.reminder

import com.m3u.data.database.model.Channel
import kotlinx.coroutines.flow.Flow

interface ReminderRepository {
    val reminders: Flow<List<Reminder>>

    suspend fun remind(channel: Channel, title: String, start: Long, end: Long)

    suspend fun forget(channel: Channel, start: Long)

    /** Android forgets the alarms when the phone restarts and when the app is updated. */
    suspend fun restore()
}
