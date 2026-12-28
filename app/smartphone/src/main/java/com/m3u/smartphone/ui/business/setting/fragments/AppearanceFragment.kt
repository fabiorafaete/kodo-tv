package com.m3u.smartphone.ui.business.setting.fragments

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.FormatSize
import androidx.compose.material.icons.rounded.HideImage
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.m3u.core.foundation.architecture.preferences.ClipMode
import com.m3u.core.foundation.architecture.preferences.PreferencesKeys
import com.m3u.core.foundation.architecture.preferences.mutablePreferenceOf
import com.m3u.core.foundation.util.basic.title
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.business.setting.components.PreferenceSection
import com.m3u.smartphone.ui.business.setting.components.SwitchSharedPreference
import com.m3u.smartphone.ui.material.components.Preference
import com.m3u.smartphone.ui.material.components.TextPreference
import com.m3u.smartphone.ui.material.ktx.plus
import com.m3u.smartphone.ui.material.model.LocalSpacing

@Composable
internal fun AppearanceFragment(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues()
) {
    val spacing = LocalSpacing.current
    var followSystemTheme by mutablePreferenceOf(PreferencesKeys.FOLLOW_SYSTEM_THEME)
    var isDarkMode by mutablePreferenceOf(PreferencesKeys.DARK_MODE)
    val dynamicColorsPreference = mutablePreferenceOf(PreferencesKeys.USE_DYNAMIC_COLORS)
    val useDynamicColors = dynamicColorsPreference.value
    val useDynamicColorsAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    var clipMode by mutablePreferenceOf(PreferencesKeys.CLIP_MODE)
    var compactDimension by mutablePreferenceOf(PreferencesKeys.COMPACT_DIMENSION)
    var noPictureMode by mutablePreferenceOf(PreferencesKeys.NO_PICTURE_MODE)

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(spacing.small),
        contentPadding = contentPadding + PaddingValues(spacing.medium),
        modifier = modifier.fillMaxSize()
    ) {
        item { PreferenceSection(stringResource(string.feat_setting_section_theme)) }
        item {
            Column(Modifier.selectableGroup()) {
                ThemeModeOption(
                    title = stringResource(string.feat_setting_theme_mode_system),
                    icon = Icons.Rounded.BrightnessAuto,
                    selected = followSystemTheme,
                    onClick = { followSystemTheme = true },
                )
                ThemeModeOption(
                    title = stringResource(string.feat_setting_theme_mode_light),
                    icon = Icons.Rounded.LightMode,
                    selected = !followSystemTheme && !isDarkMode,
                    onClick = {
                        isDarkMode = false
                        followSystemTheme = false
                    },
                )
                ThemeModeOption(
                    title = stringResource(string.feat_setting_theme_mode_dark),
                    icon = Icons.Rounded.DarkMode,
                    selected = !followSystemTheme && isDarkMode,
                    onClick = {
                        isDarkMode = true
                        followSystemTheme = false
                    },
                )
            }
        }
        item {
            SwitchSharedPreference(
                title = string.feat_setting_use_dynamic_colors,
                content = string.feat_setting_use_dynamic_colors_unavailable.takeUnless { useDynamicColorsAvailable },
                icon = Icons.Rounded.ColorLens,
                checked = useDynamicColors && useDynamicColorsAvailable,
                onChanged = {
                    dynamicColorsPreference.value = !useDynamicColors
                },
                enabled = useDynamicColorsAvailable
            )
        }
        item { PreferenceSection(stringResource(string.feat_setting_section_video)) }
        item {
            TextPreference(
                title = stringResource(string.feat_setting_clip_mode).title(),
                icon = Icons.Rounded.FitScreen,
                trailing = when (clipMode) {
                    ClipMode.ADAPTIVE -> stringResource(string.feat_setting_clip_mode_adaptive)
                    ClipMode.CLIP -> stringResource(string.feat_setting_clip_mode_clip)
                    ClipMode.STRETCHED -> stringResource(string.feat_setting_clip_mode_stretched)
                    else -> ""
                }.title(),
                onClick = {
                    clipMode = when (clipMode) {
                        ClipMode.ADAPTIVE -> ClipMode.CLIP
                        ClipMode.CLIP -> ClipMode.STRETCHED
                        ClipMode.STRETCHED -> ClipMode.ADAPTIVE
                        else -> ClipMode.ADAPTIVE
                    }
                }
            )
        }
        // Only shown to whoever turned them on before and may want to go back.
        if (compactDimension) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_compact_dimension,
                    icon = Icons.Rounded.FormatSize,
                    checked = compactDimension,
                    onChanged = { compactDimension = !compactDimension }
                )
            }
        }
        if (noPictureMode) {
            item {
                SwitchSharedPreference(
                    title = string.feat_setting_no_picture_mode,
                    content = string.feat_setting_no_picture_mode_description,
                    icon = Icons.Rounded.HideImage,
                    checked = noPictureMode,
                    onChanged = { noPictureMode = !noPictureMode }
                )
            }
        }
    }
}

@Composable
private fun ThemeModeOption(
    title: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Preference(
        title = title,
        icon = icon,
        selected = selected,
        role = Role.RadioButton,
        onClick = onClick,
        trailing = { RadioButton(selected = selected, onClick = null) },
    )
}
