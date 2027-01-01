package com.m3u.smartphone.ui.material.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import com.m3u.smartphone.ui.material.model.LocalSpacing

/**
 * The name of a title over the bottom of its poster, which often has its own name drawn there. Only
 * for the eyes: the card says the same, and some screen readers would read both.
 */
@Composable
internal fun PosterTitle(text: String, modifier: Modifier = Modifier) {
    val spacing = LocalSpacing.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = Color.White,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clearAndSetSemantics {}
            .fillMaxWidth()
            .background(SHADE)
            .padding(
                start = spacing.small,
                end = spacing.small,
                top = spacing.large,
                bottom = spacing.small
            )
    )
}

/** Already dark where the text begins, or the two names would mix. */
private val SHADE = Brush.verticalGradient(
    0f to Color.Transparent,
    0.35f to Color.Black.copy(alpha = 0.8f),
    1f to Color.Black.copy(alpha = 0.95f)
)
