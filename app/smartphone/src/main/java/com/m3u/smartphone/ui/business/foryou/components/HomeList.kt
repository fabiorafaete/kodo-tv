package com.m3u.smartphone.ui.business.foryou.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.m3u.smartphone.ui.common.helper.LocalHelper
import com.m3u.smartphone.ui.common.helper.Metadata
import com.m3u.smartphone.ui.common.helper.useRailNav
import com.m3u.smartphone.ui.material.ktx.plus
import com.m3u.smartphone.ui.material.model.LocalHazeState
import com.m3u.smartphone.ui.material.model.LocalSpacing
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlin.math.absoluteValue

/** The first screen from top to bottom. The picture behind it fades as it scrolls. */
@Composable
internal fun HomeList(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit
) {
    val spacing = LocalSpacing.current
    val windowInfo = LocalWindowInfo.current
    val helper = LocalHelper.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val headlineAspectRatio = Metadata.headlineAspectRatio(helper.useRailNav)

    val state = rememberLazyListState()
    val viewportStartOffset by remember {
        derivedStateOf {
            if (state.firstVisibleItemIndex == 0) state.firstVisibleItemScrollOffset
            else -Int.MAX_VALUE
        }
    }
    LaunchedEffect(windowInfo.containerSize.width) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { viewportStartOffset }
                .onEach {
                    Metadata.headlineFraction = it.absoluteValue
                        .times(headlineAspectRatio)
                        .div(windowInfo.containerSize.width)
                        .coerceIn(0f, 1f)
                }
                .onCompletion { Metadata.headlineFraction = 1f }
                .launchIn(this)
        }
    }
    LazyColumn(
        state = state,
        contentPadding = PaddingValues(vertical = spacing.medium) + contentPadding,
        verticalArrangement = Arrangement.spacedBy(spacing.medium),
        modifier = modifier.hazeSource(LocalHazeState.current),
        content = content
    )
}
