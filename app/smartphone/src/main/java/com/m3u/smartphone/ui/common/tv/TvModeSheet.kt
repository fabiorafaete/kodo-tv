package com.m3u.smartphone.ui.common.tv

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m3u.data.tv.mode.TvConnectResult
import com.m3u.data.tv.mode.TvDevice
import com.m3u.data.tv.mode.TvKind
import com.m3u.data.tv.mode.TvSession
import com.m3u.i18n.R.string

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TvModeSheet(
    onDismissRequest: () -> Unit,
    viewModel: TvModeViewModel = hiltViewModel(),
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val step by viewModel.step.collectAsStateWithLifecycle()

    ModalBottomSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = {
            viewModel.reset()
            onDismissRequest()
        },
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = stringResource(string.ui_tv_mode_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            when (val current = step) {
                TvModeStep.Choose -> DeviceList(devices, viewModel::connect)
                is TvModeStep.Connecting -> Connecting(current.device)
                is TvModeStep.EnterCode -> CodeEntry(current.device, viewModel::submitCode)
                is TvModeStep.Finished -> Outcome(
                    device = current.device,
                    result = current.result,
                    onRetry = { viewModel.connect(current.device) },
                    onChooseAnother = viewModel::reset,
                )
            }
            session?.let { ActiveSession(it, viewModel::stop) }
        }
    }
}

@Composable
private fun DeviceList(
    devices: List<TvDevice>,
    onSelect: (TvDevice) -> Unit,
) {
    Text(
        text = stringResource(string.ui_tv_mode_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    devices.forEach { device ->
        ListItem(
            headlineContent = { Text(device.name) },
            supportingContent = {
                Text(
                    stringResource(
                        when (device.kind) {
                            TvKind.SAMSUNG -> string.ui_tv_mode_kind_samsung
                            TvKind.LG -> string.ui_tv_mode_kind_lg
                            TvKind.GOOGLE_TV -> string.ui_tv_mode_kind_google
                            TvKind.PANASONIC -> string.ui_tv_mode_kind_panasonic
                            TvKind.MEDIA_SOURCE -> string.ui_tv_mode_kind_source
                        }
                    )
                )
            },
            leadingContent = { Icon(Icons.Rounded.Tv, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable(role = Role.Button) { onSelect(device) },
        )
    }
    Progress(
        stringResource(
            if (devices.isEmpty()) string.ui_tv_mode_searching else string.ui_tv_mode_searching_more
        )
    )
}

@Composable
private fun Connecting(device: TvDevice) {
    Progress(stringResource(string.ui_tv_mode_connecting, device.name))
    if (device.kind == TvKind.SAMSUNG || device.kind == TvKind.LG) {
        Text(
            text = stringResource(string.ui_tv_mode_allow_on_tv),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun CodeEntry(device: TvDevice, onSubmit: (String) -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    val complete = code.length == CODE_LENGTH
    Text(
        text = stringResource(string.ui_tv_mode_enter_code, device.name),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    OutlinedTextField(
        value = code,
        onValueChange = { value ->
            code = value.uppercase().filter { it in CODE_CHARACTERS }.take(CODE_LENGTH)
        },
        label = { Text(stringResource(string.ui_tv_mode_code_label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { if (complete) onSubmit(code) }),
        modifier = Modifier.fillMaxWidth(),
    )
    Button(
        onClick = { onSubmit(code) },
        enabled = complete,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(string.ui_tv_mode_connect))
    }
}

@Composable
private fun Outcome(
    device: TvDevice,
    result: TvConnectResult,
    onRetry: () -> Unit,
    onChooseAnother: () -> Unit,
) {
    Text(
        text = when (result) {
            TvConnectResult.OPENED -> stringResource(string.ui_tv_mode_opened, device.name)
            TvConnectResult.PICK_SOURCE ->
                stringResource(string.ui_tv_mode_pick_source, device.name)

            TvConnectResult.NOT_LOADED -> stringResource(string.ui_tv_mode_not_loaded)
            TvConnectResult.DENIED -> stringResource(string.ui_tv_mode_denied)
            TvConnectResult.WRONG_CODE -> stringResource(string.ui_tv_mode_wrong_code)
            TvConnectResult.UNREACHABLE -> stringResource(string.ui_tv_mode_unreachable)
            TvConnectResult.NO_WIFI -> stringResource(string.ui_tv_mode_no_wifi)
            TvConnectResult.EMPTY_LIBRARY -> stringResource(string.ui_tv_mode_empty_library)
        },
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (result != TvConnectResult.OPENED && result != TvConnectResult.PICK_SOURCE) {
            Button(onClick = onRetry) { Text(stringResource(string.ui_tv_mode_retry)) }
        }
        TextButton(onClick = onChooseAnother) {
            Text(stringResource(string.ui_tv_mode_choose_another))
        }
    }
}

@Composable
private fun ActiveSession(session: TvSession, onStop: () -> Unit) {
    if (session.connectedHost == null) {
        Text(
            text = stringResource(string.ui_tv_mode_address, session.address),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Text(
        text = stringResource(string.ui_tv_mode_active),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TextButton(onClick = onStop) { Text(stringResource(string.data_tv_mode_stop)) }
}

@Composable
private fun Progress(text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
        },
    ) {
        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
        Text(text = text, style = MaterialTheme.typography.bodyMedium)
    }
}

private const val CODE_LENGTH = 6
private const val CODE_CHARACTERS = "0123456789ABCDEF"
