@file:Suppress("unused")

package com.m3u.data.repository

import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.channel.ChannelRepositoryImpl
import com.m3u.data.repository.media.MediaRepository
import com.m3u.data.repository.media.MediaRepositoryImpl
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.playlist.PlaylistRepositoryImpl
import com.m3u.data.repository.parental.ParentalControl
import com.m3u.data.repository.parental.ParentalControlImpl
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.data.repository.programme.ProgrammeRepositoryImpl
import com.m3u.data.repository.match.MatchRepository
import com.m3u.data.repository.match.MatchRepositoryImpl
import com.m3u.data.repository.theme.ColorSchemeRepository
import com.m3u.data.repository.theme.ColorSchemeRepositoryImpl
import com.m3u.data.reminder.ReminderRepository
import com.m3u.data.reminder.ReminderRepositoryImpl
import com.m3u.data.repository.series.SeriesRepository
import com.m3u.data.repository.series.SeriesRepositoryImpl
import com.m3u.data.repository.title.TitleDetailsRepository
import com.m3u.data.repository.title.TitleDetailsStore
import com.m3u.data.repository.tv.TvRepository
import com.m3u.data.repository.tv.TvRepositoryImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal interface RepositoryModule {
    @Binds
    @Singleton
    fun bindColorSchemeRepository(
        repository: ColorSchemeRepositoryImpl
    ): ColorSchemeRepository

    @Binds
    @Singleton
    fun bindPlaylistRepository(
        repository: PlaylistRepositoryImpl
    ): PlaylistRepository

    @Binds
    @Singleton
    fun bindChannelRepository(
        repository: ChannelRepositoryImpl
    ): ChannelRepository

    @Binds
    @Singleton
    fun bindProgrammeRepository(
        repositoryImpl: ProgrammeRepositoryImpl
    ): ProgrammeRepository

    @Binds
    @Singleton
    fun bindMediaRepository(
        repository: MediaRepositoryImpl
    ): MediaRepository

    @Binds
    @Singleton
    fun bindTvRepository(
        repository: TvRepositoryImpl
    ): TvRepository

    @Binds
    fun bindParentalControl(
        parentalControl: ParentalControlImpl
    ): ParentalControl

    @Binds
    fun bindSeriesRepository(
        repository: SeriesRepositoryImpl
    ): SeriesRepository

    @Binds
    fun bindTitleDetailsRepository(
        store: TitleDetailsStore
    ): TitleDetailsRepository

    @Binds
    @Singleton
    fun bindMatchRepository(
        repository: MatchRepositoryImpl
    ): MatchRepository

    @Binds
    @Singleton
    fun bindReminderRepository(
        repository: ReminderRepositoryImpl
    ): ReminderRepository
}
