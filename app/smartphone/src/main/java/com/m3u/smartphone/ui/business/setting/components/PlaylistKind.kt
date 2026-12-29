package com.m3u.smartphone.ui.business.setting.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.isSeries
import com.m3u.data.database.model.isVod
import com.m3u.data.database.model.type
import com.m3u.i18n.R.plurals
import com.m3u.i18n.R.string

/** An account becomes three playlists with the same name: this tells them apart. */
@Composable
internal fun Playlist.kindLabel(): String? = when {
    isSeries -> stringResource(string.feat_setting_playlist_kind_series)
    isVod -> stringResource(string.feat_setting_playlist_kind_movies)
    type == DataSource.Xtream.TYPE_LIVE -> stringResource(string.feat_setting_playlist_kind_live)
    else -> null
}

@Composable
internal fun Playlist.countLabel(count: Int): String = pluralStringResource(
    when {
        isSeries -> plurals.feat_setting_playlist_series_count
        isVod -> plurals.feat_setting_playlist_movie_count
        else -> plurals.feat_setting_playlist_channel_count
    },
    count,
    count,
)
