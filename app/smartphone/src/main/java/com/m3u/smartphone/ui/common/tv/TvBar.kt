package com.m3u.smartphone.ui.common.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.common.ProgrammeNow
import com.m3u.smartphone.ui.material.model.LocalSpacing

/** What is on the TV, for whoever left the player: leads back to its controls. */
@Composable
internal fun TvBar(
    onOpenControls: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TvViewModel = hiltViewModel(),
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val title by viewModel.title.collectAsStateWithLifecycle()
    val programme by viewModel.programme.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val spacing = LocalSpacing.current

    AnimatedVisibility(visible = session != null && title != null, modifier = modifier) {
        Card(
            colors = CardDefaults.cardColors(MaterialTheme.colorScheme.primaryContainer),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.medium, vertical = spacing.small),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(
                            onClickLabel = stringResource(string.ui_tv_open_controls),
                            role = Role.Button,
                            onClick = onOpenControls,
                        )
                        .padding(horizontal = spacing.medium, vertical = 12.dp),
                ) {
                    Text(
                        text = title.orEmpty(),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    programme?.let {
                        ProgrammeNow(
                            programme = it,
                            color = LocalContentColor.current.copy(0.8f),
                            timeColor = LocalContentColor.current,
                        )
                    }
                    Text(
                        text = stringResource(string.ui_tv_playing_on, session?.device?.name.orEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = viewModel::playOrPause) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(
                            if (isPlaying) string.ui_action_pause else string.ui_action_play
                        ),
                    )
                }
            }
        }
    }
}
