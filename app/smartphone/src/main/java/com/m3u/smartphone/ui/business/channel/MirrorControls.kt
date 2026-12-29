package com.m3u.smartphone.ui.business.channel

import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.m3u.i18n.R.string

/** What the phone offers while its mirrored TV plays the video. */
@Composable
internal fun MirrorControls(
    useVertical: Boolean,
    onLeaveMirror: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var isDark by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .safeDrawingPadding()
            .padding(start = 24.dp, end = 24.dp, top = 72.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(string.feat_channel_mirror_title),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            textAlign = TextAlign.Center,
        )
        if (useVertical) {
            Text(
                text = stringResource(string.feat_channel_mirror_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.75f),
                textAlign = TextAlign.Center,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.Center) {
            Button(onClick = { isDark = true }) {
                Text(stringResource(string.feat_channel_mirror_darken))
            }
            TextButton(onClick = onLeaveMirror) {
                Text(stringResource(string.feat_channel_mirror_leave))
            }
        }
    }
    if (isDark) DarkScreen(onLight = { isDark = false })
}

/** Black and at the lowest brightness, but on: turning it off would end the mirroring. */
@Composable
private fun DarkScreen(onLight: () -> Unit) {
    Dialog(
        onDismissRequest = onLight,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        )
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            view.keepScreenOn = true
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                window.setDimAmount(1f)
                window.attributes = window.attributes.apply {
                    screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                }
                window.insetsController?.hide(WindowInsets.Type.systemBars())
            }
            onDispose { view.keepScreenOn = false }
        }
        val description = stringResource(string.feat_channel_mirror_dark)
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = stringResource(string.feat_channel_mirror_light),
                    role = Role.Button,
                    onClick = onLight,
                )
                .semantics { contentDescription = description }
        )
    }
}
