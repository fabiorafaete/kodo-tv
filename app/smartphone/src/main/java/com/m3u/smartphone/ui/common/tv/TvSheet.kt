package com.m3u.smartphone.ui.common.tv

import android.annotation.SuppressLint
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m3u.data.tv.cast.TvConnectResult
import com.m3u.data.tv.cast.TvDevice
import com.m3u.i18n.R.string

/** Chooses the TV, and is where the person disconnects from it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TvSheet(
    onDismissRequest: () -> Unit,
    onOpenInAnotherApp: (() -> Unit)? = null,
    viewModel: TvViewModel = hiltViewModel(),
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val attempt by viewModel.attempt.collectAsStateWithLifecycle()

    ModalBottomSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = {
            viewModel.forgetProblem()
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
                text = stringResource(string.ui_tv_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            val connected = session
            val current = attempt
            when {
                current != null && current.problem == null ->
                    Progress(stringResource(string.ui_tv_connecting, current.device.name))

                connected != null -> {
                    KeepRunningWithScreenOff()
                    Message(stringResource(string.ui_tv_connected, connected.device.name))
                    Button(onClick = viewModel::disconnect, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(string.data_tv_disconnect))
                    }
                }

                else -> {
                    current?.problem?.let { problem ->
                        Message(
                            stringResource(
                                if (problem == TvConnectResult.NO_WIFI) string.ui_tv_no_wifi
                                else string.ui_tv_unreachable
                            )
                        )
                    }
                    DeviceList(viewModel)
                }
            }
            if (onOpenInAnotherApp != null) {
                TextButton(onClick = onOpenInAnotherApp) {
                    Text(stringResource(string.feat_channel_open_in_external_app))
                }
            }
        }
    }
}

@Composable
private fun DeviceList(viewModel: TvViewModel) {
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    Text(
        text = stringResource(string.ui_tv_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    devices.forEach { device: TvDevice ->
        ListItem(
            headlineContent = { Text(device.name) },
            leadingContent = { Icon(Icons.Rounded.Tv, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable(role = Role.Button) { viewModel.connect(device) },
        )
    }
    Progress(
        stringResource(if (devices.isEmpty()) string.ui_tv_searching else string.ui_tv_searching_more)
    )
}

@Composable
private fun Message(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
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

/** Asks Android, once per connection and only while it is missing, not to pause the app. */
@SuppressLint("BatteryLife") // The TV depends on the phone while its screen is off.
@Composable
private fun KeepRunningWithScreenOff() {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        val power = context.getSystemService(PowerManager::class.java)
        if (power.isIgnoringBatteryOptimizations(context.packageName)) return@LaunchedEffect
        val request = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            "package:${context.packageName}".toUri(),
        )
        // Some TV boxes and tablets do not have this screen.
        runCatching { context.startActivity(request) }
    }
}
