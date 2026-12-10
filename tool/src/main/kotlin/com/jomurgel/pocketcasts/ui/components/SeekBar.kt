package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlin.math.roundToInt

/**
 * The player's seek bar: drag the thumb, or tap anywhere along it. While a
 * drag is under way [onScrub] reports where it is (so the times can follow)
 * and the audio doesn't move until the finger lifts.
 */
@Composable
fun SeekBar(
    fraction: Float,
    onSeek: (Float) -> Unit,
    onScrub: (Float?) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = LightThemeTokens.colors
    var widthPx by remember { mutableIntStateOf(1) }
    var thumbPx by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val seek by rememberUpdatedState(onSeek)
    val scrub by rememberUpdatedState(onScrub)
    val shown = (dragging ?: fraction).coerceIn(0f, 1f)
    val at = { x: Float -> (x / widthPx).coerceIn(0f, 1f) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(60.lp3Dp())
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .semantics {
                contentDescription = "Seek"
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { dragging = at(it.x).also { f -> scrub(f) } },
                    onDragEnd = {
                        dragging?.let { seek(it) }
                        dragging = null
                        scrub(null)
                    },
                    onDragCancel = {
                        dragging = null
                        scrub(null)
                    },
                ) { change, _ ->
                    change.consume()
                    dragging = at(change.position.x).also { f -> scrub(f) }
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { seek(at(it.x)) }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        // Drawn the same either way: where you are matters even before the audio loads.
        val ink = colors.content
        Box(Modifier.fillMaxWidth().height(6.lp3Dp()).background(colors.contentSecondary))
        Box(Modifier.fillMaxWidth(shown).height(6.lp3Dp()).background(ink))
        Box(
            Modifier
                .offset { IntOffset((shown * widthPx - thumbPx / 2f).roundToInt(), 0) }
                .size(44.lp3Dp())
                .onSizeChanged { thumbPx = it.width }
                .background(ink, CircleShape),
        )
    }
}
