package com.m3u.smartphone.ui.business.setting.fragments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m3u.business.setting.ParentalControlViewModel
import com.m3u.data.repository.parental.ParentalState
import com.m3u.data.repository.parental.PinAnswer
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.setting.components.PinDialog
import com.m3u.smartphone.ui.business.setting.components.PinTask
import com.m3u.smartphone.ui.material.ktx.plus
import com.m3u.smartphone.ui.material.model.LocalSpacing

@Composable
internal fun ParentalControlFragment(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    viewModel: ParentalControlViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ParentalControlContent(
        state = state,
        onLock = viewModel::lock,
        onSubmit = viewModel::submit,
        contentPadding = contentPadding,
        modifier = modifier,
    )
}

private suspend fun ParentalControlViewModel.submit(
    task: PinTask,
    current: String,
    new: String,
): PinAnswer = when (task) {
    PinTask.CREATE -> {
        create(new)
        PinAnswer.Right
    }

    PinTask.UNLOCK -> unlock(current)
    PinTask.CHANGE -> change(current, new)
    PinTask.REMOVE -> remove(current)
}

@Composable
internal fun ParentalControlContent(
    state: ParentalState,
    onLock: () -> Unit,
    onSubmit: suspend (task: PinTask, current: String, new: String) -> PinAnswer,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val spacing = LocalSpacing.current
    var task by rememberSaveable { mutableStateOf<PinTask?>(null) }
    Column(
        verticalArrangement = Arrangement.spacedBy(spacing.medium),
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding + PaddingValues(spacing.medium))
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(spacing.small),
            // What the buttons did is heard without looking for it.
            modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
        ) {
            Text(
                text = stringResource(
                    when (state) {
                        ParentalState.OFF -> string.feat_parental_state_off
                        ParentalState.LOCKED -> string.feat_parental_state_locked
                        ParentalState.UNLOCKED -> string.feat_parental_state_unlocked
                    }
                ),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    when (state) {
                        ParentalState.OFF -> string.feat_parental_state_off_description
                        ParentalState.LOCKED -> string.feat_parental_state_locked_description
                        ParentalState.UNLOCKED -> string.feat_parental_state_unlocked_description
                    }
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = {
                when (state) {
                    ParentalState.OFF -> task = PinTask.CREATE
                    ParentalState.LOCKED -> task = PinTask.UNLOCK
                    ParentalState.UNLOCKED -> onLock()
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
        ) {
            Text(
                stringResource(
                    when (state) {
                        ParentalState.OFF -> string.feat_parental_create
                        ParentalState.LOCKED -> string.feat_parental_unlock
                        ParentalState.UNLOCKED -> string.feat_parental_lock
                    }
                )
            )
        }
        if (state != ParentalState.OFF) {
            listOf(
                PinTask.CHANGE to string.feat_parental_change,
                PinTask.REMOVE to string.feat_parental_remove,
            ).forEach { (other, label) ->
                OutlinedButton(
                    onClick = { task = other },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                ) {
                    Text(stringResource(label))
                }
            }
        }
    }
    task?.let { asked ->
        PinDialog(
            task = asked,
            onSubmit = { current, new -> onSubmit(asked, current, new) },
            onDismiss = { task = null },
        )
    }
}

/** Shows [content] only after the PIN, when there is one. */
@Composable
internal fun BehindPin(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    viewModel: ParentalControlViewModel = hiltViewModel(),
    content: @Composable () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    if (state != ParentalState.LOCKED) {
        content()
        return
    }
    val spacing = LocalSpacing.current
    var isAsking by rememberSaveable { mutableStateOf(false) }
    Column(
        verticalArrangement = Arrangement.spacedBy(spacing.medium),
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding + PaddingValues(spacing.medium))
    ) {
        Text(
            text = stringResource(string.feat_parental_hidden_locked),
            style = MaterialTheme.typography.bodyLarge,
        )
        Button(
            onClick = { isAsking = true },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
        ) {
            Text(stringResource(string.feat_parental_unlock_title))
        }
    }
    if (isAsking) {
        PinDialog(
            task = PinTask.UNLOCK,
            onSubmit = { current, _ -> viewModel.unlock(current) },
            onDismiss = { isAsking = false },
        )
    }
}
