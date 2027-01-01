@file:Suppress("unused")

package com.m3u.data.database

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.m3u.data.database.dao.ChannelDao
import com.m3u.data.database.dao.ColorSchemeDao
import com.m3u.data.database.dao.EpisodeDao
import com.m3u.data.database.dao.PlaylistDao
import com.m3u.data.database.dao.ProgrammeDao
import com.m3u.data.database.dao.ProviderDao
import com.m3u.data.database.example.ColorSchemeExample
import com.m3u.data.extension.security.CredentialVault
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object DatabaseModule {
    /** Only in a public beta deletion test package; nothing leads out of it. */
    private const val UNPUBLISHED_VERSION = 15
    private const val WRITE_CACHE_KIB = 8 * 1024

    @Provides
    @Singleton
    fun provideDatabase(
        @ApplicationContext context: Context,
        credentialVault: CredentialVault,
    ): M3UDatabase = Room.databaseBuilder(
        context,
        M3UDatabase::class.java,
        "m3u-database"
    )
        // Any other version without a migration must fail, not erase what people saved.
        .fallbackToDestructiveMigrationFrom(dropAllTables = false, UNPUBLISHED_VERSION)
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = false)
        .addCallback(
            object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    super.onCreate(db)
                    ColorSchemeExample.invoke(db)
                }

                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    // For the connection that writes: with the default, a large import keeps
                    // reading the pages of the indices again.
                    db.execSQL("PRAGMA cache_size = -$WRITE_CACHE_KIB")
                }
            }
        )
        .addMigrations(*DatabaseMigrations.all(credentialVault))
        .build()

    @Provides
    @Singleton
    fun provideChannelDao(
        database: M3UDatabase
    ): ChannelDao = database.channelDao()

    @Provides
    @Singleton
    fun providePlaylistDao(
        database: M3UDatabase
    ): PlaylistDao = database.playlistDao()

    @Provides
    @Singleton
    fun provideProgrammeDao(
        database: M3UDatabase
    ): ProgrammeDao = database.programmeDao()

    @Provides
    @Singleton
    fun provideEpisodeDao(
        database: M3UDatabase
    ): EpisodeDao = database.episodeDao()

    @Provides
    @Singleton
    fun provideColorSchemeDao(
        database: M3UDatabase
    ): ColorSchemeDao = database.colorSchemeDao()

    @Provides
    @Singleton
    fun provideProviderDao(
        database: M3UDatabase
    ): ProviderDao = database.providerDao()
}
