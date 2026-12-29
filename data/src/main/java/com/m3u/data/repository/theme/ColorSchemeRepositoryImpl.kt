package com.m3u.data.repository.theme

import com.m3u.data.database.dao.ColorSchemeDao
import com.m3u.data.database.model.ColorScheme
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

internal class ColorSchemeRepositoryImpl @Inject constructor(
    private val colorSchemeDao: ColorSchemeDao,
) : ColorSchemeRepository {
    override fun observeAll(): Flow<List<ColorScheme>> = colorSchemeDao.observeAll()

    override suspend fun addAll(colorSchemes: List<ColorScheme>) =
        colorSchemeDao.insertAll(*colorSchemes.toTypedArray())

    override suspend fun replace(previous: ColorScheme?, replacement: ColorScheme) =
        colorSchemeDao.replace(previous, replacement)
}
