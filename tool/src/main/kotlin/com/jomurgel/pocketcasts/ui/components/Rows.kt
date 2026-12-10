package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable

/** A thin bar: [fraction] of it in the content colour over a secondary track. */
@Composable
fun ProgressLine(fraction: Float, modifier: Modifier = Modifier, heightPx: Int = 6) {
    val colors = LightThemeTokens.colors
    Box(modifier.height(heightPx.lp3Dp()).background(colors.contentSecondary)) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .background(colors.content),
        )
    }
}

/** The small round mark for "new". */
@Composable
fun NewDot(modifier: Modifier = Modifier) {
    Box(modifier.size(18.lp3Dp()).background(LightThemeTokens.colors.content, CircleShape))
}

/** A grey uppercase heading over a group of rows. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, topPx: Int = 32) {
    SlowText(
        text = text,
        style = SlowStyle.LABEL,
        secondary = true,
        maxLines = 1,
        modifier = modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = topPx.lp3Dp(), bottom = 8.lp3Dp()),
    )
}

/** The 96 px round play button on episode rows; filled while that episode plays. */
@Composable
fun RoundPlayButton(playing: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LightThemeTokens.colors
    Box(
        modifier = modifier
            .width(120.lp3Dp())
            .height(144.lp3Dp())
            .lightClickable(onClickLabel = if (playing) "Pause" else "Play", role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(96.lp3Dp())
                .background(if (playing) colors.content else colors.background, CircleShape)
                .border(5.lp3Dp(), colors.content, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            SlowIcon(
                icon = if (playing) SlowIcons.PAUSE else SlowIcons.PLAY,
                sizePx = 44,
                tint = if (playing) colors.background else colors.content,
            )
        }
    }
}

/**
 * One episode in a list. [topLine] is the date and length on a show's own
 * screen, or the show's name in the mixed lists; [bottomLine] is what shows
 * under the title when there's no progress bar.
 */
@Composable
fun EpisodeRow(
    topLine: String,
    title: String,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
    isNew: Boolean = false,
    downloaded: Boolean = false,
    played: Boolean = false,
    playing: Boolean = false,
    progress: Float? = null,
    progressLabel: String? = null,
    bottomLine: String? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 40.lp3Dp(), end = 60.lp3Dp(), top = 20.lp3Dp(), bottom = 20.lp3Dp()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.lp3Dp()),
    ) {
        Column(Modifier.weight(1f).lightClickable(onClickLabel = "Open episode", onClick = onOpen)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.lp3Dp())) {
                if (isNew) NewDot()
                SlowText(topLine, SlowStyle.META, secondary = true, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                if (downloaded) SlowIcon(SlowIcons.DOWNLOADED, 40, tint = LightThemeTokens.colors.contentSecondary, contentDescription = "Downloaded")
                if (played) SlowIcon(SlowIcons.CHECK, 40, tint = LightThemeTokens.colors.contentSecondary, contentDescription = "Played")
            }
            SlowText(title, SlowStyle.TITLE, secondary = played, maxLines = 2)
            if (progress != null) {
                Row(
                    modifier = Modifier.padding(top = 12.lp3Dp()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.lp3Dp()),
                ) {
                    ProgressLine(progress, Modifier.width(240.lp3Dp()))
                    progressLabel?.let { SlowText(it, SlowStyle.CAPTION, secondary = true, maxLines = 1) }
                }
            } else if (bottomLine != null) {
                SlowText(bottomLine, SlowStyle.CAPTION, secondary = true, maxLines = 1)
            }
        }
        RoundPlayButton(playing = playing, onClick = onPlay)
    }
}

/** What sits at the right of a [SettingsRow]. */
sealed interface RowEnd {
    data object None : RowEnd
    data class Toggle(val on: Boolean) : RowEnd

    /** The current choice; tapping the row moves to the next one. */
    data class Value(val text: String) : RowEnd
}

/** A 144 px settings row. Disabled rows stay visible in grey, holding space for what's coming. */
@Composable
fun SettingsRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    end: RowEnd = RowEnd.None,
    enabled: Boolean = true,
) {
    val colors = LightThemeTokens.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(144.lp3Dp())
            .lightClickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.lp3Dp()),
    ) {
        SlowText(label, SlowStyle.TITLE, secondary = !enabled, maxLines = 1, modifier = Modifier.weight(1f))
        val ink = if (enabled) colors.content else colors.contentSecondary
        when (end) {
            RowEnd.None -> Unit
            is RowEnd.Toggle -> Box(
                modifier = Modifier
                    .width(104.lp3Dp())
                    .height(56.lp3Dp())
                    .border(5.lp3Dp(), ink, RoundedCornerShape(28.lp3Dp()))
                    .padding(horizontal = 6.lp3Dp()),
                contentAlignment = if (end.on) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Box(Modifier.size(34.lp3Dp()).background(ink, CircleShape))
            }
            is RowEnd.Value -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.lp3Dp()),
            ) {
                SlowText(end.text, SlowStyle.LABEL, secondary = true, maxLines = 1)
                SlowIcon(SlowIcons.CHEVRON_DOWN, 40, tint = colors.contentSecondary)
            }
        }
    }
}

/** The episode screen's square-ish buttons, and Up Next's smaller ones. [filled] marks the main one, or one that's on. */
@Composable
fun ActionButton(
    label: String,
    icon: SlowIcons,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    heightPx: Int = 160,
    iconPx: Int = 60,
    enabled: Boolean = true,
    gapPx: Int = 8,
) {
    val colors = LightThemeTokens.colors
    val shape = RoundedCornerShape(20.lp3Dp())
    val edge = if (enabled) colors.content else colors.contentSecondary
    val ink = if (filled) colors.background else edge
    Column(
        modifier = modifier
            .height(heightPx.lp3Dp())
            .background(if (filled) edge else colors.background, shape)
            .border(5.lp3Dp(), edge, shape)
            .lightClickable(enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(gapPx.lp3Dp(), Alignment.CenterVertically),
    ) {
        SlowIcon(icon, iconPx, tint = ink)
        SlowText(label, SlowStyle.BUTTON, color = ink, maxLines = 1)
    }
}

/** The 144 px rounded button, like SIGN IN. [filled] is the one to press, or one that's busy. */
@Composable
fun PillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
) {
    val colors = LightThemeTokens.colors
    val shape = RoundedCornerShape(72.lp3Dp())
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(144.lp3Dp())
            .background(if (filled) colors.content else colors.background, shape)
            .border(6.lp3Dp(), colors.content, shape)
            .lightClickable(role = Role.Button, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SlowText(
            text = label,
            style = SlowStyle.PILL,
            color = if (filled) colors.background else colors.content,
            maxLines = 1,
        )
    }
}
