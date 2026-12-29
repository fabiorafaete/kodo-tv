package com.m3u.smartphone.ui.common.tv

import android.media.session.MediaController
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.m3u.data.tv.cast.TvCast
import kotlinx.coroutines.launch

/** While a TV is connected, the volume buttons of this screen are the TV's, even with the video paused. */
internal fun ComponentActivity.sendVolumeButtonsTo(tvCast: TvCast) {
    lifecycleScope.launch {
        tvCast.mediaToken.collect { token ->
            mediaController = token?.let { MediaController(this@sendVolumeButtonsTo, it) }
        }
    }
}
