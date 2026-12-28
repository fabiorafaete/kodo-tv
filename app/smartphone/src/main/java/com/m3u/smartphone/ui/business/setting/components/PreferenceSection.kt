package com.m3u.smartphone.ui.business.setting.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.m3u.smartphone.ui.material.model.LocalSpacing

/** Title of a group of preferences; screen readers can jump between them. */
@Composable
internal fun PreferenceSection(title: String, modifier: Modifier = Modifier) {
    val spacing = LocalSpacing.current
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = spacing.medium, top = spacing.medium, bottom = spacing.extraSmall)
            .semantics { heading() },
    )
}
