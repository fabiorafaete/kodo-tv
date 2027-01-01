package com.m3u.smartphone.ui.business.channel.components

import android.annotation.SuppressLint
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardDoubleArrowUp
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.constraintlayout.compose.ConstraintLayout
import androidx.paging.compose.LazyPagingItems
import com.m3u.data.database.model.Programme
import com.m3u.data.database.model.ProgrammeRange
import com.m3u.data.database.model.ProgrammeRange.Companion.HOUR_LENGTH
import com.m3u.i18n.R.string
import com.m3u.smartphone.TimeUtils.formatEOrSh
import com.m3u.smartphone.TimeUtils.toEOrSh
import com.m3u.smartphone.ui.material.components.FontFamilies
import com.m3u.smartphone.ui.material.model.LocalSpacing
import eu.wewox.minabox.MinaBox
import eu.wewox.minabox.MinaBoxItem
import eu.wewox.minabox.MinaBoxScrollDirection
import eu.wewox.minabox.MinaBoxState
import eu.wewox.minabox.rememberSaveableMinaBoxState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.absoluteValue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private enum class Zoom(val time: Float) {
    DEFAULT(1f), ZOOM_1_5(1.5f), ZOOM_2(2f), ZOOM_5(5f)
}

@Composable
internal fun ProgramGuide(
    isPanelExpanded: Boolean,
    programmes: LazyPagingItems<Programme>,
    range: ProgrammeRange,
    reminderStarts: Set<Long>,
    modifier: Modifier = Modifier,
    minaBoxState: MinaBoxState = rememberSaveableMinaBoxState(),
    height: Float = rememberHourHeight(),
    padding: Float = 16f,
    currentTimelineHeight: Float = 48f,
    scrollOffset: Int = -120,
    onProgrammePressed: (Programme) -> Unit
) {
    val spacing = LocalSpacing.current

    val currentMilliseconds by produceCurrentMillisecondState()
    val coroutineScope = rememberCoroutineScope()

    var zoom: Zoom by remember { mutableStateOf(Zoom.DEFAULT) }
    val zoomIn = {
        zoom = when (zoom) {
            Zoom.DEFAULT -> Zoom.ZOOM_1_5
            Zoom.ZOOM_1_5 -> Zoom.ZOOM_2
            Zoom.ZOOM_2 -> Zoom.ZOOM_5
            Zoom.ZOOM_5 -> Zoom.DEFAULT
        }
    }
    val zoomGestureModifier = Modifier.pointerInput(Unit) {
        detectTapGestures(onDoubleTap = { zoomIn() })
    }
    val currentHeight: Float by animateFloatAsState(
        targetValue = height * zoom.time,
        label = "minabox-cell-height"
    )

    val currentTimelineOffset by remember(range.start) {
        derivedStateOf {
            (currentMilliseconds - range.start).toFloat() / HOUR_LENGTH * currentHeight
        }
    }

    val animateToCurrentTimeline: suspend () -> Unit by rememberUpdatedState {
        minaBoxState.animateTo(
            0f,
            currentTimelineOffset + scrollOffset
        )
    }

    if (isPanelExpanded) {
        LaunchedEffect(Unit) {
            animateToCurrentTimeline()
        }
    }

    @SuppressLint("UnusedBoxWithConstraintsScope")
    BoxWithConstraints {
        MinaBox(
            state = minaBoxState,
            scrollDirection = MinaBoxScrollDirection.VERTICAL,
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .then(zoomGestureModifier)
                .then(modifier)
        ) {
            // clock
            items(
                count = ((range.end - range.start) / 1000 / 60 / 60).toInt(),
                layoutInfo = { hour ->
                    MinaBoxItem(
                        x = 0f,
                        y = currentHeight * hour + padding * 3,
                        width = padding * 2,
                        height = currentHeight
                    )
                }
            ) {
                Canvas(
                    modifier = Modifier.fillMaxSize()
                ) {
                    repeat(12) { index ->
                        drawLine(
                            Color.LightGray,
                            Offset(0f, currentHeight / 12 * index),
                            Offset(size.width, currentHeight / 12 * index)
                        )
                    }
                }
            }
            // programmes
            items(
                count = programmes.itemCount,
                layoutInfo = { index ->
                    val programme = programmes[index]
                    if (programme != null) {
                        val start = programme.start
                        val end = programme.end
                        MinaBoxItem(
                            x = padding,
                            y = currentHeight * (start - range.start) / HOUR_LENGTH + padding * 3,
                            width = (constraints.maxWidth - padding * 2)
                                .coerceAtLeast(0f),
                            height = (currentHeight * (end - start) / HOUR_LENGTH - padding)
                                .coerceAtLeast(0f)
                        )
                    } else {
                        MinaBoxItem(0f, 0f, 0f, 0f)
                    }
                }
            ) { index ->
                val programme = programmes[index]
                if (programme != null) {
                    ProgrammeCell(
                        programme = programme,
                        inReminder = programme.start in reminderStarts,
                        onPressed = { onProgrammePressed(programme) },
                        onZoom = zoomIn
                    )
                } else {
                    // Placeholder
                }
            }

            // current timeline
            items(
                count = 1,
                layoutInfo = {
                    MinaBoxItem(
                        x = 0f,
                        y = currentTimelineOffset + padding * 2,
                        width = constraints.maxWidth.toFloat(),
                        height = currentTimelineHeight
                    )
                }
            ) {
                CurrentTimelineCell(
                    milliseconds = currentMilliseconds
                )
            }

            // current timeline background placeholder
            items(count = 1, layoutInfo = {
                MinaBoxItem(
                    x = 0f,
                    y = currentTimelineOffset + padding * 2,
                    width = constraints.maxWidth.toFloat(),
                    height = constraints.maxHeight.toFloat()
                )
            }) {}
        }
        Controls(
            animateToCurrentTimeline = {
                coroutineScope.launch { animateToCurrentTimeline() }
            },
            modifier = Modifier
                .padding(spacing.medium)
                .align(Alignment.BottomEnd)
        )
    }
}

@Composable
@Suppress("Unused")
private fun TimelineCell(
    startEdge: Long,
    index: Int,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified
) {
    val contentColor = color.takeOrElse { LocalContentColor.current }
    Canvas(modifier.fillMaxSize()) {
        val currentHeight = size.height
        val start = Instant.fromEpochMilliseconds(
            startEdge + index * HOUR_LENGTH
        )
            .toLocalDateTime(TimeZone.currentSystemDefault())
            .toEOrSh()
        val end = Instant.fromEpochMilliseconds(
            startEdge + (index + 1) * HOUR_LENGTH
        )
            .toLocalDateTime(TimeZone.currentSystemDefault())
            .toEOrSh()
            // cross midnight
            .let { if (it < start) it + 24 else it }

        repeat(1) { index ->
            val currentTimeline = start + (end - start) / 12 * index
            if ((currentTimeline - currentTimeline).absoluteValue < HOUR_LENGTH / 12) {
                drawLine(
                    color = contentColor,
                    start = Offset(
                        0f,
                        currentHeight * (currentTimeline - start)
                    ),
                    end = Offset(
                        size.width,
                        currentHeight * (currentTimeline - start)
                    ),
                    strokeWidth = 2f
                )
            } else {
                drawLine(
                    color = contentColor,
                    start = Offset(
                        size.width / 3f,
                        currentHeight * (currentTimeline - start)
                    ),
                    end = Offset(
                        size.width,
                        currentHeight * (currentTimeline - start)
                    )
                )
            }
        }
    }
}

@Composable
private fun ProgrammeCell(
    programme: Programme,
    inReminder: Boolean,
    modifier: Modifier = Modifier,
    onPressed: () -> Unit,
    onZoom: () -> Unit
) {
    val currentOnPressed by rememberUpdatedState(onPressed)
    val spacing = LocalSpacing.current
    val formatLocale = LocalConfiguration.current.locales[0]

    val start = Instant.fromEpochMilliseconds(programme.start)
        .toLocalDateTime(TimeZone.currentSystemDefault())
        .toEOrSh()
        .formatEOrSh(use12HourFormat = false, locale = formatLocale)
    val end = Instant.fromEpochMilliseconds(programme.end)
        .toLocalDateTime(TimeZone.currentSystemDefault())
        .toEOrSh()
        .formatEOrSh(use12HourFormat = false, locale = formatLocale)
    // The same for screen readers in a cell of any height.
    val spoken = listOf("$start - $end", programme.title, programme.description)
        .filter(String::isNotBlank)
        .joinToString()
    val reminderState = stringResource(string.ui_state_programme_reminder)
    val detailsLabel = stringResource(string.ui_action_programme_details)
    val content = @Composable { isShort: Boolean ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(spacing.small),
        ) {
            if (isShort) {
                // One line is all that fits.
                Text(
                    text = "$start  ${programme.title}",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamilies.LexendExa
                )
                return@Column
            }
            Text(
                text = "$start - $end",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                color = LocalContentColor.current.copy(0.65f),
                fontFamily = FontFamilies.LexendExa
            )
            Text(
                text = programme.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium,
                fontFamily = FontFamilies.LexendExa
            )
            Text(
                text = programme.description,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamilies.LexendExa
            )
        }
    }
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.95f else 1f,
        label = "programme-cell-scale",
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioHighBouncy,
            stiffness = Spring.StiffnessMediumLow
        )
    )
    val currentColor by animateColorAsState(
        targetValue = if (inReminder) MaterialTheme.colorScheme.tertiary
        else MaterialTheme.colorScheme.tertiaryContainer,
        label = "programme-cell-color"
    )
    val currentContentColor by animateColorAsState(
        targetValue = if (inReminder) MaterialTheme.colorScheme.onTertiary
        else MaterialTheme.colorScheme.onTertiaryContainer,
        label = "programme-cell-color"
    )
    Surface(
        color = currentColor,
        contentColor = currentContentColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = AbsoluteRoundedCornerShape(4.dp),
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            // A tap is what people try first, and what screen readers can do.
            .combinedClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClickLabel = detailsLabel,
                role = Role.Button,
                onLongClick = currentOnPressed,
                onDoubleClick = onZoom,
                onClick = currentOnPressed
            )
            .semantics {
                contentDescription = spoken
                // The color says it to those who see it.
                if (inReminder) stateDescription = reminderState
            }
            .then(modifier)
    ) {
        BoxWithConstraints(Modifier.clearAndSetSemantics { }) {
            content(maxHeight < SHORT_CELL * LocalDensity.current.fontScale)
        }
    }
}

@Composable
private fun CurrentTimelineCell(
    milliseconds: Long,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current

    val formatLocale = LocalConfiguration.current.locales[0]

    val color = MaterialTheme.colorScheme.error
    val contentColor = MaterialTheme.colorScheme.onError
    val currentMilliseconds by rememberUpdatedState(milliseconds)
    val time = remember(currentMilliseconds, formatLocale) {
        Instant
            .fromEpochMilliseconds(currentMilliseconds)
            .toLocalDateTime(TimeZone.currentSystemDefault())
            .formatEOrSh(
                twelveHourClock = false,
                ignoreSeconds = false,
                locale = formatLocale,
            )
    }
    Box(contentAlignment = Alignment.CenterEnd) {
        Canvas(
            modifier
                .requiredHeight(24.dp)
                .fillMaxWidth()
                .zIndex(2f)
        ) {
            drawLine(
                color = color,
                start = Offset(
                    x = 0f,
                    y = size.minDimension / 2
                ),
                end = Offset(
                    x = size.maxDimension,
                    y = size.minDimension / 2
                ),
                strokeWidth = Stroke.DefaultMiter
            )
        }
        Text(
            text = time,
            color = contentColor,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = FontFamilies.LexendExa,
            ),
            modifier = Modifier
                .padding(horizontal = spacing.medium)
                .clip(AbsoluteRoundedCornerShape(spacing.small))
                .zIndex(4f)
                .background(color)
                .padding(horizontal = spacing.extraSmall)
        )
    }
}


@Composable
private fun Controls(
    animateToCurrentTimeline: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ConstraintLayout(
        modifier = modifier
    ) {
        val (scroll) = createRefs()
        SmallFloatingActionButton(
            elevation = FloatingActionButtonDefaults.elevation(0.dp),
            onClick = animateToCurrentTimeline,
            modifier = Modifier.constrainAs(scroll) {
                this.end.linkTo(parent.end)
                this.bottom.linkTo(parent.bottom)
            }
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardDoubleArrowUp,
                contentDescription = stringResource(string.ui_action_scroll_to_current_timeline)
            )
        }
    }
}

@Composable
private fun produceCurrentMillisecondState(
    duration: Duration = 1.seconds
): State<Long> = produceState(
    initialValue = Clock.System.now().toEpochMilliseconds()
) {
    launch {
        while (true) {
            delay(duration)
            value = Clock.System.now().toEpochMilliseconds()
        }
    }
}

private val SHORT_CELL = 60.dp
private val HOUR_HEIGHT = 160.dp

/** Tall enough for the name of a programme of a quarter of an hour. */
@Composable
private fun rememberHourHeight(): Float = with(LocalDensity.current) {
    HOUR_HEIGHT.toPx() * fontScale.coerceIn(1f, 2f)
}
