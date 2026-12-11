package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which panel, if any, is open over a screen. Lives in the screen's view
 * model, whose onBackPressed returns [close], so the back key and an edge
 * swipe both shut the panel before they leave the screen.
 */
class OverlayState<T : Any> {
    private val _open = MutableStateFlow<T?>(null)
    val open: StateFlow<T?> = _open.asStateFlow()

    fun show(panel: T) {
        _open.value = panel
    }

    /** True if a panel was open, so the back press was used up. */
    fun close(): Boolean {
        val wasOpen = _open.value != null
        _open.value = null
        return wasOpen
    }
}

/** A panel that covers the whole screen, like Sort and view. */
@Composable
fun FullScreenPanel(
    title: String,
    onClose: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(LightThemeTokens.colors.background)) {
        TopBar(title = title, left = BarAction.Icon(SlowIcons.CLOSE, "Close", onClick = onClose), right = null)
        LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth(), content = content)
    }
}

/**
 * A sheet rising from the bottom over a dimmed screen, like the sleep timer.
 * Tapping the dimmed part closes it. [trailing] is the current value shown
 * across from the title.
 */
@Composable
fun BoxScope.BottomSheet(
    title: String,
    trailing: String?,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LightThemeTokens.colors
    val shape = RoundedCornerShape(topStart = 40.lp3Dp(), topEnd = 40.lp3Dp())
    Box(
        Modifier
            .matchParentSize()
            .background(colors.background.copy(alpha = 0.6f))
            .lightClickable(hapticsEnabled = false, onClickLabel = "Close", onClick = onDismiss),
    )
    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .background(colors.background, shape)
            .topEdge(width = 6.lp3Dp(), radius = 40.lp3Dp(), color = colors.content)
            .padding(top = 24.lp3Dp(), bottom = 40.lp3Dp()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.lp3Dp())
                .padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SlowText(title, SlowStyle.MENU, maxLines = 1, modifier = Modifier.weight(1f))
            trailing?.let { SlowText(it, SlowStyle.LABEL, secondary = true, maxLines = 1) }
        }
        content()
    }
}

/** One choice in a panel: the big menu type, with a check on the current one. */
@Composable
fun ChoiceRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    note: String? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(144.lp3Dp())
            .lightClickable(role = Role.RadioButton, onClick = onClick)
            .padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SlowText(label, SlowStyle.MENU, maxLines = 1, modifier = Modifier.weight(1f))
        note?.let { SlowText(it, SlowStyle.LABEL, secondary = true, maxLines = 1) }
        if (selected) SlowIcon(SlowIcons.CHECK, 64, contentDescription = "Selected")
    }
}

/** Asked before an episode streams over mobile data. */
@Composable
fun StreamPrompt(onStream: () -> Unit, onStreamAlways: () -> Unit, onCancel: () -> Unit) {
    FullScreenPanel(title = "Mobile data", onClose = onCancel) {
        SlowText(
            text = "You're on mobile data. Stream this episode?",
            style = SlowStyle.TITLE,
            modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 16.lp3Dp(), bottom = 32.lp3Dp()),
        )
        MenuRow("Stream", onStream)
        MenuRow("Stream and don't ask again", onStreamAlways)
        MenuRow("Cancel", onCancel)
    }
}

/** One action in a panel, in the big menu type. [enabled] false greys it out. */
@Composable
fun MenuRow(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(144.lp3Dp())
            .lightClickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SlowText(label, SlowStyle.MENU, secondary = !enabled, maxLines = 1)
    }
}

/**
 * A rule along the top of a sheet that follows its rounded corners down to
 * the sides and stops there, so the sheet has no outline at its sides or foot.
 */
@Composable
private fun Modifier.topEdge(width: Dp, radius: Dp, color: Color): Modifier = drawBehind {
    val w = width.toPx()
    val r = radius.toPx()
    val inset = w / 2
    val path = Path().apply {
        moveTo(inset, r)
        arcTo(Rect(inset, inset, 2 * r - inset, 2 * r - inset), 180f, 90f, forceMoveTo = false)
        lineTo(size.width - r, inset)
        arcTo(Rect(size.width - 2 * r + inset, inset, size.width - inset, 2 * r - inset), 270f, 90f, forceMoveTo = false)
    }
    drawPath(path, color, style = Stroke(w))
}
