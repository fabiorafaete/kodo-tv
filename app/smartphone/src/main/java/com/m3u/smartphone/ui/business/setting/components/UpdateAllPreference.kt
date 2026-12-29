package com.m3u.smartphone.ui.business.setting.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.m3u.business.setting.PlaylistUpdateStep
import com.m3u.business.setting.PlaylistsUpdateState
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.material.components.Preference

/** Everything the person would otherwise update playlist by playlist. */
@Composable
internal fun UpdateAllPreference(
    state: PlaylistsUpdateState,
    enabled: Boolean,
    onUpdate: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val running = state as? PlaylistsUpdateState.Running
    Preference(
        title = stringResource(
            if (running != null) string.feat_setting_update_all_cancel
            else string.feat_setting_update_all
        ),
        content = when (state) {
            PlaylistsUpdateState.Idle -> stringResource(string.feat_setting_update_all_description)
            is PlaylistsUpdateState.Running -> stringResource(
                string.feat_setting_update_all_progress,
                state.position,
                state.total,
                state.step.label(),
            )

            is PlaylistsUpdateState.Finished -> if (state.failures == 0) {
                stringResource(string.feat_setting_update_all_succeeded)
            } else {
                stringResource(
                    string.feat_setting_update_all_failed,
                    state.failures,
                    state.total,
                )
            }
        },
        icon = Icons.Rounded.Sync,
        enabled = running != null || enabled,
        role = Role.Button,
        onClick = if (running != null) onCancel else onUpdate,
        trailing = running?.let {
            {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier
                        .size(24.dp)
                        .clearAndSetSemantics { },
                )
            }
        },
        modifier = modifier
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag("settings-update-all"),
    )
}

@Composable
private fun PlaylistUpdateStep.label(): String {
    val content = if (isGuide) {
        stringResource(string.feat_setting_playlist_kind_guide)
    } else {
        playlist.kindLabel()
    }
    return listOfNotNull(content, playlist.title.takeIf(String::isNotBlank)).joinToString(" · ")
}
