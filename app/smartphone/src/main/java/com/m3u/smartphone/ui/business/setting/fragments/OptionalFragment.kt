package com.m3u.smartphone.ui.business.setting.fragments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Details
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Loop
import androidx.compose.material.icons.rounded.PictureInPicture
import androidx.compose.material.icons.rounded.Recommend
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ReplayCircleFilled
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.m3u.core.foundation.architecture.preferences.ConnectTimeout
import com.m3u.core.foundation.architecture.preferences.PlaylistStrategy
import com.m3u.core.foundation.architecture.preferences.PreferencesKeys
import com.m3u.core.foundation.architecture.preferences.ReconnectMode
import com.m3u.core.foundation.architecture.preferences.UnseensMilliseconds
import com.m3u.core.foundation.architecture.preferences.mutablePreferenceOf
import com.m3u.core.foundation.util.basic.title
import com.m3u.i18n.R.string
import com.m3u.i18n.R.plurals
import com.m3u.smartphone.ui.business.setting.components.PreferenceSection
import com.m3u.smartphone.ui.business.setting.components.SwitchSharedPreference
import com.m3u.smartphone.ui.material.components.TextPreference
import com.m3u.smartphone.ui.material.ktx.plus
import com.m3u.smartphone.ui.material.model.LocalSpacing
import kotlin.time.DurationUnit
import kotlin.time.toDuration

@Composable
internal fun OptionalFragment(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    // Rarely needed: only shown to whoever changed them before and may want to go back.
    var zappingMode by mutablePreferenceOf(PreferencesKeys.ZAPPING_MODE)
    var panel by mutablePreferenceOf(PreferencesKeys.PLAYER_PANEL)
    var screenRotating by mutablePreferenceOf(PreferencesKeys.SCREEN_ROTATING)
    var screencast by mutablePreferenceOf(PreferencesKeys.SCREENCAST)
    var twelveHourClock by mutablePreferenceOf(PreferencesKeys.CLOCK_MODE)
    var tunneling by mutablePreferenceOf(PreferencesKeys.TUNNELING)
    var fullInfoPlayer by mutablePreferenceOf(PreferencesKeys.FULL_INFO_PLAYER)
    var slider by mutablePreferenceOf(PreferencesKeys.SLIDER)
    var alwaysShowReplay by mutablePreferenceOf(PreferencesKeys.ALWAYS_SHOW_REPLAY)
    var connectTimeout by mutablePreferenceOf(PreferencesKeys.CONNECT_TIMEOUT)
    var unseensMilliseconds by mutablePreferenceOf(PreferencesKeys.UNSEENS_MILLISECONDS)
    var remoteControl by mutablePreferenceOf(PreferencesKeys.REMOTE_CONTROL)
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(spacing.small),
        contentPadding = contentPadding + PaddingValues(spacing.medium),
        modifier = modifier.fillMaxSize()
    ) {
        item { PreferenceSection(stringResource(string.feat_setting_section_player)) }
        item {
            var reconnectMode by mutablePreferenceOf(PreferencesKeys.RECONNECT_MODE)
            TextPreference(
                title = stringResource(string.feat_setting_reconnect_mode).title(),
                icon = Icons.Rounded.Loop,
                trailing = when (reconnectMode) {
                    ReconnectMode.RETRY -> stringResource(string.feat_setting_reconnect_mode_retry)
                    ReconnectMode.RECONNECT -> stringResource(string.feat_setting_reconnect_mode_reconnect)
                    else -> stringResource(string.feat_setting_reconnect_mode_no)
                },
                onClick = {
                    reconnectMode = when (reconnectMode) {
                        ReconnectMode.RETRY -> ReconnectMode.RECONNECT
                        ReconnectMode.RECONNECT -> ReconnectMode.NO
                        else -> ReconnectMode.RETRY
                    }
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
            TextPreference(
                title = stringResource(string.feat_setting_sync_mode).title(),
                icon = Icons.Rounded.Sync,
                trailing = when (playlistStrategy) {
                    PlaylistStrategy.ALL -> stringResource(string.feat_setting_sync_mode_all)
                    PlaylistStrategy.KEEP -> stringResource(string.feat_setting_sync_mode_keep)
                    else -> ""
                }.title(),
                onClick = {
                    playlistStrategy = when (playlistStrategy) {
                        PlaylistStrategy.ALL -> PlaylistStrategy.KEEP
                        else -> PlaylistStrategy.ALL
                    }
                }
            )
        }
        if (zappingMode) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_zapping_mode,
                    content = string.feat_setting_zapping_mode_description,
                    icon = Icons.Rounded.PictureInPicture,
                    checked = zappingMode,
                    onChanged = { zappingMode = !zappingMode }
                )
            }
        }
        if (!panel) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_player_panel,
                    content = string.feat_setting_player_panel_description,
                    icon = Icons.Rounded.Unarchive,
                    checked = panel,
                    onChanged = { panel = !panel }
                )
            }
        }
        if (screenRotating) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_screen_rotating,
                    content = string.feat_setting_screen_rotating_description,
                    icon = Icons.Rounded.ScreenRotation,
                    checked = screenRotating,
                    onChanged = { screenRotating = !screenRotating }
                )
            }
        }
        if (!screencast) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_screencast,
                    icon = Icons.Rounded.Cast,
                    checked = screencast,
                    onChanged = { screencast = !screencast }
                )
            }
        }
        if (twelveHourClock) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_epg_clock_mode,
                    icon = Icons.Rounded.AccessTime,
                    checked = twelveHourClock,
                    onChanged = { twelveHourClock = !twelveHourClock }
                )
            }
        }
        if (tunneling) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_tunneling,
                    content = string.feat_setting_tunneling_description,
                    icon = Icons.Rounded.FlashOn,
                    checked = tunneling,
                    onChanged = { tunneling = !tunneling }
                )
            }
        }
        if (fullInfoPlayer) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_full_info_player,
                    content = string.feat_setting_full_info_player_description,
                    icon = Icons.Rounded.Details,
                    checked = fullInfoPlayer,
                    onChanged = { fullInfoPlayer = !fullInfoPlayer }
                )
            }
        }
        if (!slider) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_slider,
                    icon = Icons.Rounded.SettingsEthernet,
                    checked = slider,
                    onChanged = { slider = !slider }
                )
            }
        }
        if (alwaysShowReplay) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_always_replay,
                    icon = Icons.Rounded.ReplayCircleFilled,
                    checked = alwaysShowReplay,
                    onChanged = { alwaysShowReplay = !alwaysShowReplay }
                )
            }
        }
        if (connectTimeout != ConnectTimeout.SHORT) {
            item {
                TextPreference(
                    title = stringResource(string.feat_setting_connect_timeout).title(),
                    icon = Icons.Rounded.Timer,
                    trailing = pluralStringResource(
                        plurals.ui_duration_seconds,
                        (connectTimeout / 1000).toInt(),
                        connectTimeout / 1000,
                    ),
                    onClick = {
                        connectTimeout = when (connectTimeout) {
                            ConnectTimeout.LONG -> ConnectTimeout.SHORT
                            ConnectTimeout.SHORT -> ConnectTimeout.LONG
                            else -> ConnectTimeout.SHORT
                        }
                    }
                )
            }
        }
        if (unseensMilliseconds != UnseensMilliseconds.DAYS_3) {
            item {
                val unseensMillisecondsText = if (
                    unseensMilliseconds > UnseensMilliseconds.DAYS_30
                ) {
                    stringResource(string.ui_never)
                } else {
                    val days = unseensMilliseconds.toDuration(DurationUnit.MILLISECONDS)
                        .toLong(DurationUnit.DAYS)
                        .toInt()
                    pluralStringResource(plurals.ui_duration_days, days, days)
                }
                TextPreference(
                    title = stringResource(string.feat_setting_unseen_limit).title(),
                    icon = Icons.Rounded.Recommend,
                    trailing = unseensMillisecondsText,
                    onClick = {
                        unseensMilliseconds = when (unseensMilliseconds) {
                            UnseensMilliseconds.DAYS_3 -> UnseensMilliseconds.DAYS_7
                            UnseensMilliseconds.DAYS_7 -> UnseensMilliseconds.DAYS_30
                            UnseensMilliseconds.DAYS_30 -> UnseensMilliseconds.NEVER
                            else -> UnseensMilliseconds.DAYS_3
                        }
                    }
                )
            }
        }
        if (remoteControl) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_remote_control,
                    content = string.feat_setting_remote_control_description,
                    icon = Icons.Rounded.SettingsRemote,
                    checked = remoteControl,
                    onChanged = { remoteControl = !remoteControl }
                )
            }
        }
    }
}
