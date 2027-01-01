package com.m3u.smartphone.ui.business.setting.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.m3u.business.setting.PlaylistsUpdateState
import com.m3u.business.setting.ServerRemovalState
import com.m3u.business.setting.canUpdate
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.isSeries
import com.m3u.data.database.model.isVod
import com.m3u.data.repository.playlist.PlaylistServer
import com.m3u.data.worker.playlistWorkTag
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.material.ktx.rememberUiBidiFormatter

/** Everything a server has, and what can be done with it as a whole. */
@Composable
internal fun ServerCard(
    server: PlaylistServer,
    counts: Map<Playlist, Int>,
    /** The name of the extension behind it, instead of the kind of source. */
    sourceName: String?,
    updateState: PlaylistsUpdateState,
    removalState: ServerRemovalState,
    enabled: Boolean,
    /** Something else is being added, updated or removed. */
    busy: Boolean,
    onUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onRemove: () -> Unit,
    onDismissRemovalFailure: () -> Unit,
    onOpenPlaylist: (Playlist) -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = rememberUiBidiFormatter().natural(server.title)
    val running = (updateState as? PlaylistsUpdateState.Running)
        ?.takeIf { it.serverKey == server.key }
    val isRemoving = removalState == ServerRemovalState.Removing(server.key)
    var confirming by rememberSaveable(server.key) { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.extraLarge,
        modifier = modifier
            .fillMaxWidth()
            .testTag("playlist-server:${playlistWorkTag(server.key)}"),
    ) {
        Column(Modifier.padding(vertical = 16.dp)) {
            ServerHeader(
                title = title,
                details = listOfNotNull(
                    sourceName ?: stringResource(server.source.resId),
                    server.host,
                ).joinToString(" · "),
                icon = server.source.icon(),
            )
            Spacer(Modifier.size(8.dp))
            server.playlists.forEach { playlist ->
                ServerContentRow(
                    playlist = playlist,
                    count = counts[playlist] ?: 0,
                    enabled = enabled && !isRemoving,
                    onClick = { onOpenPlaylist(playlist) },
                )
            }
            ServerStatus(server.key, updateState, removalState)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp),
            ) {
                if (server.canUpdate) {
                    // Says which server, because there may be several of these on the screen.
                    ServerButton(
                        text = stringResource(
                            if (running != null) string.feat_setting_update_all_cancel
                            else string.feat_setting_update_all
                        ),
                        serverTitle = title,
                        icon = if (running != null) Icons.Rounded.Close else Icons.Rounded.Sync,
                        enabled = running != null || (enabled && !busy),
                        onClick = if (running != null) onCancelUpdate else onUpdate,
                    )
                }
                ServerButton(
                    text = server.removeLabel(),
                    serverTitle = title,
                    icon = Icons.Rounded.Delete,
                    enabled = enabled && !busy,
                    isDestructive = true,
                    onClick = {
                        onDismissRemovalFailure()
                        confirming = true
                    },
                )
            }
        }
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            icon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
            title = {
                Text(
                    stringResource(
                        if (server.isAccount) string.feat_setting_server_remove_title
                        else string.feat_playlist_configuration_remove_playlist_title
                    )
                )
            },
            text = {
                Text(
                    stringResource(
                        if (server.isAccount) string.feat_setting_server_remove_message
                        else string.feat_playlist_configuration_remove_playlist_message,
                        title,
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        onRemove()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.testTag("playlist-server-remove-confirm"),
                ) {
                    Text(server.removeLabel())
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun ServerHeader(title: String, details: String, icon: ImageVector) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .semantics(mergeDescendants = true) { heading() },
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(28.dp),
        )
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge.copy(
                    textDirection = TextDirection.ContentOrLtr,
                ),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = details,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ServerContentRow(
    playlist: Playlist,
    count: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.38f)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag("playlist-management-item:${playlistWorkTag(playlist.url)}")
            .heightIn(min = 56.dp)
            .padding(horizontal = 18.dp, vertical = 8.dp),
    ) {
        Icon(
            imageVector = when {
                playlist.isSeries -> Icons.Rounded.VideoLibrary
                playlist.isVod -> Icons.Rounded.Movie
                else -> Icons.Rounded.LiveTv
            },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = playlist.countLabel(count),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ServerStatus(
    serverKey: String,
    updateState: PlaylistsUpdateState,
    removalState: ServerRemovalState,
) {
    val running = (updateState as? PlaylistsUpdateState.Running)
        ?.takeIf { it.serverKey == serverKey }
    val finished = (updateState as? PlaylistsUpdateState.Finished)
        ?.takeIf { it.serverKey == serverKey }
    val isRemoving = removalState == ServerRemovalState.Removing(serverKey)
    val removalFailed = removalState == ServerRemovalState.Failed(serverKey)
    val text = when {
        isRemoving -> stringResource(string.feat_setting_server_removing)
        removalFailed -> stringResource(string.feat_setting_server_remove_failed)
        running != null -> stringResource(
            string.feat_setting_update_all_progress,
            running.position,
            running.total,
            if (running.step.isGuide) {
                stringResource(string.feat_setting_playlist_kind_guide)
            } else {
                running.step.playlist.kindLabel()
                    ?: stringResource(string.feat_setting_playlist_kind_live)
            },
        )

        finished == null -> return
        finished.failures == 0 -> stringResource(string.feat_setting_update_all_succeeded)
        else -> stringResource(
            string.feat_setting_update_all_failed,
            finished.failures,
            finished.total,
        )
    }
    val hasFailed = removalFailed || (finished != null && finished.failures > 0)
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (hasFailed) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (running != null || isRemoving) {
            LinearProgressIndicator(
                Modifier
                    .fillMaxWidth()
                    .clearAndSetSemantics { }
            )
        }
    }
}

@Composable
private fun ServerButton(
    text: String,
    serverTitle: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    isDestructive: Boolean = false,
) {
    val modifier = Modifier.semantics { contentDescription = "$text: $serverTitle" }
    val content: @Composable () -> Unit = {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        // The description of the button already says it.
        Text(text, Modifier.clearAndSetSemantics { })
    }
    if (isDestructive) {
        TextButton(
            onClick = onClick,
            enabled = enabled,
            colors = ButtonDefaults.textButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
            ),
            modifier = modifier,
        ) { content() }
    } else {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier,
        ) { content() }
    }
}

@Composable
private fun PlaylistServer.removeLabel(): String = stringResource(
    if (isAccount) string.feat_setting_server_remove
    else string.feat_playlist_configuration_remove_playlist
)

private fun DataSource.icon(): ImageVector = when (this) {
    DataSource.M3U -> Icons.Rounded.Link
    DataSource.Xtream -> Icons.Rounded.Cloud
    DataSource.Emby, DataSource.Jellyfin, DataSource.Provider -> Icons.Rounded.Extension
    else -> Icons.AutoMirrored.Rounded.List
}
