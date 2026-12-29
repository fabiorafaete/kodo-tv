package com.m3u.smartphone.ui.material.components.mask

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import androidx.annotation.IntRange
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.time.Duration

@Stable
interface MaskState {
    val visible: Boolean
    val locked: Boolean
    fun wake(duration: Duration = Duration.ZERO)
    fun sleep()
    // Lock the mask until the [unlock] is called.
    // While any key is not unlocked the mask will always visible
    fun lock(key: Any)
    fun unlock(key: Any, delay: Duration = Duration.ZERO)
    fun unlockAll(delay: Duration = Duration.ZERO)
    fun intercept(interceptor: MaskInterceptor?)
}

fun MaskState.toggle() {
    if (!visible) wake() else sleep()
}

private const val SCREEN_READER_LOCK = "screen-reader"

private class MaskStateCoroutineImpl(
    @IntRange(from = 1) minDuration: Long = MaskDefaults.MIN_DURATION_SECOND,
    coroutineScope: CoroutineScope
) : MaskState, CoroutineScope by coroutineScope {
    /** Changes with the accessibility settings, which must not lose the state in use. */
    var minDuration: Long by mutableLongStateOf(minDuration)
    private var currentTime: Long by mutableLongStateOf(systemClock)
    private var lastTime: Long by mutableLongStateOf(0L)
    private var explicitlySleeping by mutableStateOf(true)
    private var keys by mutableStateOf<Set<Any>>(emptySet())
    override val locked: Boolean get() = keys.isNotEmpty()

    override val visible: Boolean by derivedStateOf {
        val before = locked || (!explicitlySleeping && currentTime - lastTime <= minDuration)
        interceptor?.invoke(before) ?: before
    }

    init {
        if (minDuration < 1L) error("minSecondDuration cannot less than 1s.")
    }

    private val tickerJob = launch {
        while (true) {
            delay(1000L)
            currentTime += 1
        }
    }

    private val systemClock: Long get() = System.currentTimeMillis() / 1000

    override fun wake(duration: Duration) {
        explicitlySleeping = false
        lastTime = currentTime + duration.inWholeMilliseconds / 1000
    }

    override fun sleep() {
        explicitlySleeping = true
        lastTime = 0
        val iterator = unlockedJobs.iterator()
        while (iterator.hasNext()) {
            val entity = iterator.next()
            unlockImpl(entity.key)
            entity.value.cancel()
        }
    }

    override fun lock(key: Any) {
        unlockedJobs.remove(key)?.cancel()
        keys += key
    }

    @Volatile
    private var unlockedJobs = mutableMapOf<Any, Job>()

    override fun unlock(key: Any, delay: Duration) {
        unlockedJobs[key] = launch {
            delay(delay)
            ensureActive()
            if (key in unlockedJobs) {
                unlockImpl(key)
            }
            unlockedJobs.remove(key)
        }
    }

    override fun unlockAll(delay: Duration) {
        // The screen reader still needs the controls afterwards.
        keys.filter { it != SCREEN_READER_LOCK }.forEach { key ->
            unlockedJobs[key] = launch {
                delay(delay)
                if (key in unlockedJobs) {
                    unlockImpl(key)
                }
                unlockedJobs.remove(key)
            }
        }
    }

    private fun unlockImpl(key: Any) {
        keys -= key
    }

    // Observable, otherwise [visible] would not notice the change.
    private var interceptor: MaskInterceptor? by mutableStateOf(null)

    override fun intercept(interceptor: MaskInterceptor?) {
        this.interceptor = interceptor
    }

    fun dispose() {
        tickerJob.cancel()
        unlockedJobs.values.forEach(Job::cancel)
        unlockedJobs.clear()
    }
}

@Composable
fun rememberMaskState(
    @IntRange(from = 1) minDuration: Long = MaskDefaults.MIN_DURATION_SECOND,
    coroutineScope: CoroutineScope = rememberCoroutineScope(),
): MaskState {
    val accessibilityManager = LocalAccessibilityManager.current
    val baseDurationMillis = minDuration.saturatedMilliseconds()
    val recommendedDurationMillis = accessibilityManager?.calculateRecommendedTimeoutMillis(
        originalTimeoutMillis = baseDurationMillis,
        containsIcons = true,
        containsText = true,
        containsControls = true,
    ) ?: baseDurationMillis
    val effectiveDuration = calculateRecommendedMaskDurationSeconds(
        baseDurationSeconds = minDuration,
        recommendedDurationMillis = recommendedDurationMillis,
    )
    val state = remember(coroutineScope) {
        MaskStateCoroutineImpl(
            minDuration = effectiveDuration,
            coroutineScope = coroutineScope,
        )
    }
    SideEffect { state.minDuration = effectiveDuration }
    val context = LocalContext.current
    DisposableEffect(state, context) {
        val sysAm = context.getSystemService(AccessibilityManager::class.java)
        fun update() {
            if (sysAm.isScreenReaderOn()) state.lock(SCREEN_READER_LOCK)
            else state.unlock(SCREEN_READER_LOCK)
        }
        update()
        val touchListener = AccessibilityManager.TouchExplorationStateChangeListener { update() }
        val serviceListener = AccessibilityManager.AccessibilityStateChangeListener { update() }
        sysAm?.addTouchExplorationStateChangeListener(touchListener)
        sysAm?.addAccessibilityStateChangeListener(serviceListener)
        onDispose {
            sysAm?.removeTouchExplorationStateChangeListener(touchListener)
            sysAm?.removeAccessibilityStateChangeListener(serviceListener)
            state.dispose()
        }
    }
    LaunchedEffect(state) {
        state.wake()
    }
    return state
}

/** Any reader counts, not only TalkBack: some let touch exploration be turned off. */
private fun AccessibilityManager?.isScreenReaderOn(): Boolean = this != null && isEnabled &&
    (isTouchExplorationEnabled ||
        getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isNotEmpty())

internal fun calculateRecommendedMaskDurationSeconds(
    baseDurationSeconds: Long,
    recommendedDurationMillis: Long,
): Long {
    require(baseDurationSeconds >= 1L)
    if (recommendedDurationMillis == Long.MAX_VALUE) return Long.MAX_VALUE
    val recommendedSeconds = recommendedDurationMillis / 1000L +
        if (recommendedDurationMillis % 1000L == 0L) 0L else 1L
    return recommendedSeconds.coerceAtLeast(baseDurationSeconds)
}

private fun Long.saturatedMilliseconds(): Long {
    return if (this > Long.MAX_VALUE / 1000L) Long.MAX_VALUE else this * 1000L
}
