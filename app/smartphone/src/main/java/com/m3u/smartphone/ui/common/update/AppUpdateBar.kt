package com.m3u.smartphone.ui.common.update

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m3u.data.update.AppUpdateState
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.material.model.LocalSpacing

/** Shows up when there is a new version, and leads through the download and the installation. */
@Composable
internal fun AppUpdateBar(
    modifier: Modifier = Modifier,
    viewModel: AppUpdateViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        if (viewModel.state.value == AppUpdateState.None) viewModel.check()
    }

    AnimatedVisibility(
        visible = state != AppUpdateState.None,
        modifier = modifier,
    ) {
        AppUpdateCard(
            state = state,
            onUpdate = viewModel::download,
            onInstall = viewModel::install,
            onCancel = viewModel::cancel,
            onDismiss = viewModel::dismiss,
        )
    }
}

@Composable
private fun AppUpdateCard(
    state: AppUpdateState,
    onUpdate: () -> Unit,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val spacing = LocalSpacing.current
    Card(
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.medium, vertical = spacing.small),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(spacing.small),
            modifier = Modifier.padding(
                start = spacing.medium,
                end = spacing.medium,
                top = spacing.medium,
                bottom = spacing.small,
            ),
        ) {
            Text(
                text = when (state) {
                    is AppUpdateState.Available ->
                        stringResource(string.ui_update_available, state.versionName)
                    is AppUpdateState.Downloading -> stringResource(string.ui_update_downloading)
                    is AppUpdateState.Ready -> stringResource(string.ui_update_ready)
                    is AppUpdateState.Failed -> stringResource(string.ui_update_failed)
                    AppUpdateState.None -> ""
                },
                style = MaterialTheme.typography.titleMedium,
                // Spoken once per step, without taking the focus away.
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (state is AppUpdateState.Downloading) {
                LinearProgressIndicator(
                    progress = { state.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(spacing.small, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state is AppUpdateState.Downloading) {
                    TextButton(onClick = onCancel) {
                        Text(stringResource(string.ui_update_cancel))
                    }
                } else {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(string.ui_update_later))
                    }
                    Button(
                        onClick = {
                            if (state is AppUpdateState.Ready) onInstall() else onUpdate()
                        },
                    ) {
                        Text(
                            stringResource(
                                when (state) {
                                    is AppUpdateState.Ready -> string.ui_update_install
                                    is AppUpdateState.Failed -> string.ui_action_retry
                                    else -> string.ui_update_now
                                }
                            )
                        )
                    }
                }
            }
        }
    }
}
