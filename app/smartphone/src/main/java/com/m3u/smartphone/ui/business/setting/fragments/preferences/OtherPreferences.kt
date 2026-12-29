package com.m3u.smartphone.ui.business.setting.fragments.preferences

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PermDeviceInformation
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.m3u.core.foundation.util.basic.title
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.common.update.AppUpdateViewModel
import com.m3u.smartphone.ui.material.components.Preference
import com.m3u.smartphone.ui.material.components.TrailingIconPreference

@Composable
internal fun OtherPreferences(
    versionName: String,
    versionCode: Int,
    modifier: Modifier = Modifier,
    updateViewModel: AppUpdateViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    Column(
        modifier = modifier
    ) {
        TrailingIconPreference(
            title = stringResource(string.feat_setting_system_setting).title(),
            content = stringResource(string.feat_setting_system_setting_description),
            icon = Icons.Rounded.PermDeviceInformation,
            trailingIcon = Icons.AutoMirrored.Rounded.OpenInNew,
            onClick = {
                val intent =
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    }
                context.startActivity(intent)
            }
        )
        Preference(
            title = stringResource(string.feat_setting_app_version).title(),
            content = "$versionName ($versionCode)",
            icon = Icons.Rounded.Info,
        )
        if (updateViewModel.isEnabled) {
            Preference(
                title = stringResource(string.ui_update_check),
                content = stringResource(string.feat_setting_app_update_description),
                icon = Icons.Rounded.SystemUpdate,
                onClick = {
                    updateViewModel.check { found ->
                        // When there is one, the update bar shows up at the top.
                        val message = when (found) {
                            true -> return@check
                            false -> string.ui_update_none
                            null -> string.ui_update_check_failed
                        }
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }
}
