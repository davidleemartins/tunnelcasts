package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable

/** Something at either end of the [TopBar]. */
sealed interface BarAction {
    /** [badge] is a small count over the icon, like the player's Up Next. */
    data class Icon(
        val icon: SlowIcons,
        val label: String,
        val badge: String? = null,
        val onClick: () -> Unit,
    ) : BarAction

    /** A word such as CLEAR. */
    data class Text(val label: String, val onClick: () -> Unit) : BarAction
}

/**
 * The 120 px bar every screen starts with: an action, a centred title, an
 * action. The sides stay the same width so the title is centred on the
 * screen, not between whatever happens to be at the ends.
 */
@Composable
fun TopBar(
    title: String?,
    left: BarAction?,
    right: BarAction?,
    modifier: Modifier = Modifier,
    wideSides: Boolean = false,
) {
    val sideWidth = if (wideSides || left is BarAction.Text || right is BarAction.Text) 200 else 120
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(120.lp3Dp())
            .padding(horizontal = 20.lp3Dp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(sideWidth.lp3Dp()).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
            left?.let { BarActionView(it) }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (title != null) {
                SlowText(text = title, style = SlowStyle.TITLE, maxLines = 1, align = TextAlign.Center)
            }
        }
        Box(Modifier.width(sideWidth.lp3Dp()).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
            right?.let { BarActionView(it) }
        }
    }
}

@Composable
private fun BarActionView(action: BarAction) {
    when (action) {
        is BarAction.Icon -> Box(
            modifier = Modifier
                .size(120.lp3Dp())
                .lightClickable(onClickLabel = action.label, role = Role.Button, onClick = action.onClick),
            contentAlignment = Alignment.Center,
        ) {
            SlowIcon(action.icon, sizePx = 80, contentDescription = action.label)
            action.badge?.let { CountBadge(it) }
        }

        is BarAction.Text -> Box(
            modifier = Modifier
                .fillMaxHeight()
                .lightClickable(role = Role.Button, onClick = action.onClick)
                .padding(horizontal = 20.lp3Dp()),
            contentAlignment = Alignment.Center,
        ) {
            SlowText(action.label, SlowStyle.ACTION, maxLines = 1)
        }
    }
}

@Composable
private fun CountBadge(count: String) {
    val colors = LightThemeTokens.colors
    Box(
        modifier = Modifier
            .offset(x = 24.lp3Dp(), y = (-24).lp3Dp())
            .size(44.lp3Dp())
            .background(colors.content, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        SlowText(count, SlowStyle.BADGE_SMALL, color = colors.background, maxLines = 1)
    }
}
