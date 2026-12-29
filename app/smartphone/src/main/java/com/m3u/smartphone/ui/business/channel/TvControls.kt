package com.m3u.smartphone.ui.business.channel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.m3u.data.database.model.Programme
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.common.ProgrammeNow

/** Says where the picture is while the phone only commands it. */
@Composable
internal fun TvControls(
    tvName: String,
    programme: Programme?,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .safeDrawingPadding()
            .padding(start = 24.dp, end = 24.dp, top = 72.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(string.ui_tv_playing_on, tvName),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            textAlign = TextAlign.Center,
        )
        if (programme != null) {
            ProgrammeNow(
                programme = programme,
                color = Color.White.copy(0.8f),
                timeColor = Color.White,
            )
        }
        TextButton(onClick = onDisconnect) {
            Text(stringResource(string.data_tv_disconnect))
        }
    }
}
