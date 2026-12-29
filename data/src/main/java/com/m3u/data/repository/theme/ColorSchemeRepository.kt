package com.m3u.data.repository.theme

import com.m3u.data.database.model.ColorScheme
import kotlinx.coroutines.flow.Flow

/** The colors the person can choose for the app. */
interface ColorSchemeRepository {
    fun observeAll(): Flow<List<ColorScheme>>

    suspend fun addAll(colorSchemes: List<ColorScheme>)

    suspend fun replace(previous: ColorScheme?, replacement: ColorScheme)
}
