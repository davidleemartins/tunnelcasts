package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable

/**
 * The bar at the foot of each screen while an episode is loaded. Its top
 * edge doubles as the progress line. Tapping the words opens the player; the
 * button plays or pauses without leaving the screen.
 */
@Composable
fun MiniPlayer(
    title: String,
    subtitle: String,
    progress: Float,
    playing: Boolean,
    onOpen: () -> Unit,
    onPlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LightThemeTokens.colors
    Column(modifier.fillMaxWidth().background(colors.background)) {
        ProgressLine(progress, Modifier.fillMaxWidth(), heightPx = 3)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(157.lp3Dp())
                .padding(start = 40.lp3Dp(), end = 20.lp3Dp()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(24.lp3Dp()),
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .lightClickable(onClickLabel = "Open player", onClick = onOpen),
                verticalArrangement = Arrangement.Center,
            ) {
                SlowText(title, SlowStyle.TITLE, maxLines = 1)
                SlowText(subtitle, SlowStyle.CAPTION, secondary = true, maxLines = 1)
            }
            Box(
                modifier = Modifier
                    .size(144.lp3Dp())
                    .lightClickable(onClickLabel = if (playing) "Pause" else "Play", role = Role.Button, onClick = onPlayPause),
                contentAlignment = Alignment.Center,
            ) {
                SlowIcon(if (playing) SlowIcons.PAUSE else SlowIcons.PLAY, 80)
            }
        }
    }
}
