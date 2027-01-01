package com.m3u.smartphone.ui.business.foryou.components.recommend

import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.m3u.business.foryou.Recommend
import com.m3u.core.foundation.wrapper.eventOf
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.smartphone.ui.common.internal.Events
import com.m3u.smartphone.ui.material.model.LocalSpacing

/** Leaves the edge of the next card in sight. */
private const val CARD_FRACTION = 0.9f

/**
 * A row, not pages: screen readers go from one card to the next in a row, but stop at the end of a
 * page, so only the first card was ever found.
 */
@Composable
internal fun RecommendGallery(
    specs: List<Recommend.Spec>,
    onPlayChannel: (Channel) -> Unit,
    navigateToPlaylist: (Playlist) -> Unit,
    onSpecChanged: (Recommend.Spec?) -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    val uriHandler = LocalUriHandler.current

    val onClick = { spec: Recommend.Spec ->
        when (spec) {
            is Recommend.UnseenSpec -> {
                onPlayChannel(spec.channel)
            }

            is Recommend.DiscoverSpec -> {
                Events.discoverCategory = eventOf(spec.category)
                navigateToPlaylist(spec.playlist)
            }

            is Recommend.CwSpec -> {
                onPlayChannel(spec.channel)
            }

            is Recommend.NewRelease -> {
                uriHandler.openUri(spec.url)
            }
        }
    }

    val state = rememberLazyListState()
    // What was just watched comes first: the row goes back to it, or it would stay out of the screen.
    val latestUrl = (specs.firstOrNull() as? Recommend.CwSpec)?.channel?.url
    var shownUrl by rememberSaveable { mutableStateOf(latestUrl) }
    LaunchedEffect(latestUrl) {
        if (latestUrl != shownUrl) {
            state.scrollToItem(0)
            shownUrl = latestUrl
        }
    }
    val first by remember { derivedStateOf { state.firstVisibleItemIndex } }
    val firstSpec = specs.getOrNull(first)
    DisposableEffect(firstSpec) {
        onSpecChanged(firstSpec)
        onDispose {
            onSpecChanged(null)
        }
    }
    LazyRow(
        state = state,
        // A card never stops cut in the middle.
        flingBehavior = rememberSnapFlingBehavior(state, SnapPosition.Start),
        contentPadding = PaddingValues(horizontal = spacing.medium),
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
        // Grows with the letters, or the title would be cut.
        modifier = modifier.height(128.dp * LocalDensity.current.fontScale.coerceAtLeast(1f))
    ) {
        // Without keys, which would keep the same card in sight when another one comes before it.
        items(specs) { spec ->
            RecommendItem(
                spec = spec,
                onClick = { onClick(spec) },
                modifier = Modifier.fillParentMaxWidth(if (specs.size > 1) CARD_FRACTION else 1f)
            )
        }
    }
}
