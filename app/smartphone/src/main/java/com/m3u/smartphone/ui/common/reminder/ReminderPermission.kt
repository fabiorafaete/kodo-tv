package com.m3u.smartphone.ui.common.reminder

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import com.m3u.i18n.R.string

private enum class Missing { NOTIFICATIONS, EXACT_TIME }

/**
 * Runs what sets a reminder once notifications are allowed, and then offers the exact time, which
 * the reminder does not depend on. Explains itself before sending anybody to the system settings.
 */
@Composable
internal fun rememberReminderPermission(): (setReminder: () -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var missing by remember { mutableStateOf<Missing?>(null) }
    // Offered once: whoever says no is not asked at every match.
    var wasExactTimeOffered by rememberSaveable { mutableStateOf(false) }

    val setReminder = { block: () -> Unit ->
        block()
        if (!wasExactTimeOffered && !context.canBeExact()) {
            wasExactTimeOffered = true
            missing = Missing.EXACT_TIME
        }
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        val block = pending
        pending = null
        if (isGranted && block != null) setReminder(block) else missing = Missing.NOTIFICATIONS
    }

    missing?.let { current ->
        val isExactTime = current == Missing.EXACT_TIME
        AlertDialog(
            onDismissRequest = { missing = null },
            title = {
                Text(
                    stringResource(
                        if (isExactTime) string.ui_reminder_exact_title
                        else string.ui_reminder_notifications_title
                    )
                )
            },
            text = {
                Text(
                    stringResource(
                        if (isExactTime) string.ui_reminder_exact_message
                        else string.ui_reminder_notifications_message
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        missing = null
                        runCatching { context.startActivity(context.settingsOf(current)) }
                    }
                ) {
                    Text(stringResource(string.ui_reminder_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = { missing = null }) {
                    Text(stringResource(string.ui_reminder_not_now))
                }
            }
        )
    }

    return { block ->
        when {
            NotificationManagerCompat.from(context).areNotificationsEnabled() -> setReminder(block)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                pending = block
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }

            else -> missing = Missing.NOTIFICATIONS
        }
    }
}

private fun Context.canBeExact(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
    getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

private fun Context.settingsOf(missing: Missing): Intent =
    if (missing == Missing.EXACT_TIME && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            Uri.fromParts("package", packageName, null)
        )
    } else {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    }
