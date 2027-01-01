package com.m3u.data.repository.programme

import com.m3u.data.database.model.Programme
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * Channels without a guide often get one entry for the whole day, with a notice or the name of the
 * provider. It does not say what is on.
 */
internal fun Programme.isNotice(): Boolean = (end - start).milliseconds >= LONGEST_PROGRAMME

private val LONGEST_PROGRAMME = 12.hours
