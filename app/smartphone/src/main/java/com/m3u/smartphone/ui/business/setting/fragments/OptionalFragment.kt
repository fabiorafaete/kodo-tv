package com.m3u.smartphone.ui.business.setting.fragments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Loop
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.m3u.core.foundation.architecture.preferences.PlaylistStrategy
import com.m3u.core.foundation.architecture.preferences.PreferencesKeys
import com.m3u.core.foundation.architecture.preferences.ReconnectMode
import com.m3u.core.foundation.architecture.preferences.mutablePreferenceOf
import com.m3u.core.foundation.util.basic.title
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.setting.components.ChoicePreference
import com.m3u.smartphone.ui.business.setting.components.PreferenceSection
import com.m3u.smartphone.ui.business.setting.components.SwitchSharedPreference
import com.m3u.smartphone.ui.material.ktx.plus
import com.m3u.smartphone.ui.material.model.LocalSpacing

@Composable
internal fun OptionalFragment(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(spacing.small),
        contentPadding = contentPadding + PaddingValues(spacing.medium),
        modifier = modifier.fillMaxSize()
    ) {
        item { PreferenceSection(stringResource(string.feat_setting_section_player)) }
        item {
            var reconnectMode by mutablePreferenceOf(PreferencesKeys.RECONNECT_MODE)
            val repeats = reconnectMode == ReconnectMode.RECONNECT
            SwitchSharedPreference(
                title = string.feat_setting_repeat_when_ended,
                content = string.feat_setting_repeat_when_ended_description,
                icon = Icons.Rounded.Loop,
                checked = repeats,
                onChanged = {
                    reconnectMode = if (repeats) ReconnectMode.NO else ReconnectMode.RECONNECT
                }
            )
        }
        item { PreferenceSection(stringResource(string.feat_setting_section_playlists)) }
        item {
            var autoRefreshChannels by mutablePreferenceOf(PreferencesKeys.AUTO_REFRESH_CHANNELS)
            SwitchSharedPreference(
                title = string.feat_setting_auto_refresh_channels,
                content = string.feat_setting_auto_refresh_channels_description,
                icon = Icons.Rounded.Refresh,
                checked = autoRefreshChannels,
                onChanged = { autoRefreshChannels = !autoRefreshChannels }
            )

        }
        item {
            var playlistStrategy by mutablePreferenceOf(PreferencesKeys.PLAYLIST_STRATEGY)
            ChoicePreference(
                title = stringResource(string.feat_setting_sync_mode).title(),
                icon = Icons.Rounded.Favorite,
                selected = playlistStrategy,
                options = listOf(
                    PlaylistStrategy.KEEP to stringResource(string.feat_setting_sync_mode_keep),
                    PlaylistStrategy.ALL to stringResource(string.feat_setting_sync_mode_all),
                ),
                onSelected = { playlistStrategy = it }
            )
        }
    }
}
