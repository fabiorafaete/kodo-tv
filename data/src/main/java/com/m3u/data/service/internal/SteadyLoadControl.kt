package com.m3u.data.service.internal

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator

private const val MEBIBYTE = 1024L * 1024L

/**
 * Starts with 1 s stored and goes on after a pause with 4 s, so that one hiccup is not followed by
 * another. Keeps up to 60 s ahead and 15 s behind for instant rewind.
 *
 * Memory is bounded: past [targetBufferBytes] only the 30 s minimum keeps loading, so high bitrate
 * streams cannot push the app out of memory.
 */
@OptIn(UnstableApi::class)
internal fun SteadyLoadControl(): LoadControl = DefaultLoadControl.Builder()
    .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
    .setBufferDurationsMs(30_000, 60_000, 1_000, 4_000)
    .setTargetBufferBytes(targetBufferBytes(Runtime.getRuntime().maxMemory()))
    .setPrioritizeTimeOverSizeThresholds(true)
    .setBackBuffer(15_000, true)
    .build()

/** A quarter of the heap, within limits that suit both small and large devices. */
internal fun targetBufferBytes(maxHeapBytes: Long): Int =
    (maxHeapBytes / 4).coerceIn(32 * MEBIBYTE, 128 * MEBIBYTE).toInt()
