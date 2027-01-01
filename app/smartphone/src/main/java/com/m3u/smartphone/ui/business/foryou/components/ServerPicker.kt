package com.m3u.smartphone.ui.business.foryou.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.m3u.business.foryou.Servers
import com.m3u.data.database.model.Playlist
import com.m3u.data.repository.playlist.PlaylistServer
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.setting.components.countLabel
import com.m3u.smartphone.ui.material.model.LocalSpacing
import kotlinx.coroutines.launch

/** Says which server is on the screen and changes it. Only for whoever has more than one. */
@Composable
internal fun ServerPicker(
    servers: Servers,
    counts: Map<Playlist, Int>,
    onChoose: (PlaylistServer) -> Unit,
    onManage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val current = servers.current
    if (current == null || servers.all.size < 2) return
    val spacing = LocalSpacing.current
    var isOpen by rememberSaveable { mutableStateOf(false) }

    val name = current.name()
    val spoken = stringResource(string.feat_foryou_server_change, name)
    OutlinedButton(
        onClick = { isOpen = true },
        contentPadding = PaddingValues(start = spacing.medium, end = spacing.small),
        modifier = modifier
            .heightIn(min = 48.dp)
            .semantics {
                role = Role.DropdownList
                contentDescription = spoken
            }
    ) {
        Icon(
            imageVector = Icons.Rounded.Dns,
            contentDescription = null,
            modifier = Modifier
                .padding(end = ButtonDefaults.IconSpacing)
                .size(ButtonDefaults.IconSize)
        )
        Text(
            text = name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Icon(imageVector = Icons.Rounded.ArrowDropDown, contentDescription = null)
    }

    if (isOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val coroutineScope = rememberCoroutineScope()
        val close = { after: () -> Unit ->
            coroutineScope.launch { sheetState.hide() }.invokeOnCompletion {
                isOpen = false
                after()
            }
            Unit
        }
        ModalBottomSheet(
            onDismissRequest = { isOpen = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(bottom = spacing.medium)
            ) {
                Text(
                    text = stringResource(string.feat_foryou_server_choose),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier
                        .padding(horizontal = spacing.medium, vertical = spacing.small)
                        .semantics { heading() }
                )
                Column(Modifier.selectableGroup()) {
                    servers.all.forEach { server ->
                        ServerOption(
                            server = server,
                            // Two with the same name are told apart by the address.
                            hasTwin = servers.all.count { it.title == server.title } > 1,
                            counts = counts,
                            isCurrent = server.key == current.key,
                            onClick = {
                                onChoose(server)
                                close {}
                            }
                        )
                    }
                }
                TextButton(
                    onClick = { close(onManage) },
                    modifier = Modifier
                        .padding(horizontal = spacing.small)
                        .heightIn(min = 48.dp)
                ) {
                    Text(stringResource(string.feat_foryou_server_manage))
                }
            }
        }
    }
}

@Composable
private fun ServerOption(
    server: PlaylistServer,
    hasTwin: Boolean,
    counts: Map<Playlist, Int>,
    isCurrent: Boolean,
    onClick: () -> Unit,
) {
    val spacing = LocalSpacing.current
    val numbers = remember(counts) { counts.mapKeys { (playlist, _) -> playlist.url } }
    val details = listOfNotNull(server.host.takeIf { hasTwin }) +
        server.playlists.map { playlist -> playlist.countLabel(numbers[playlist.url] ?: 0) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.medium),
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = isCurrent, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 64.dp)
            .padding(horizontal = spacing.medium, vertical = spacing.small)
    ) {
        RadioButton(selected = isCurrent, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(
                text = server.name(),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = details.joinToString(" • "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PlaylistServer.name(): String = title.trim()
    .ifEmpty { stringResource(string.feat_foryou_imported_playlist_title) }
