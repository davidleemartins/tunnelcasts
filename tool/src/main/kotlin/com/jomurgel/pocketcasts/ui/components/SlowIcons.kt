package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightThemeTokens

/** One stroke or fill of an icon, in a 24x24 box. A null [stroke] means filled. */
internal class IconPart(val d: String, val stroke: Float? = null)

private fun circle(cx: Float, cy: Float, r: Float) =
    "M${cx - r},${cy}a$r,$r 0 1,0 ${2 * r},0a$r,$r 0 1,0 ${-2 * r},0"

/** The comps' icons, traced from their SVGs so the tool draws exactly what was designed. */
enum class SlowIcons(internal vararg val parts: IconPart) {
    BACK(IconPart("M15 4l-8 8 8 8", 1.75f)),
    REMOVE(IconPart("M6 6l12 12M18 6L6 18", 2f)),
    CLOSE(IconPart("M6 6l12 12M18 6L6 18", 1.75f)),
    CLOSE_DOWN(IconPart("M4 8l8 8 8-8", 1.75f)),
    SEARCH(IconPart(circle(10.5f, 10.5f, 6.5f), 1.75f), IconPart("M15.5 15.5L21 21", 1.75f)),
    SETTINGS(
        IconPart("M4 7h9M19 7h1M4 17h3M13 17h7", 1.75f),
        IconPart(circle(16f, 7f, 2.5f), 1.75f),
        IconPart(circle(10f, 17f, 2.5f), 1.75f),
    ),
    MORE(IconPart(circle(5f, 12f, 1.6f)), IconPart(circle(12f, 12f, 1.6f)), IconPart(circle(19f, 12f, 1.6f))),
    PLAY(IconPart("M8 4.5l12 7.5-12 7.5z")),
    PLAY_WIDE(IconPart("M7 4.5l13 7.5-13 7.5z")),
    PAUSE(IconPart("M6 4h4v16H6zM14 4h4v16h-4z")),
    QUEUE(IconPart("M4 6h12M4 12h12M4 18h7", 1.75f), IconPart("M15 15l5 3-5 3z"), IconPart("M15 15l5 3-5 3z", 1.75f)),
    QUEUE_ADD(IconPart("M4 6h11M4 12h11M4 18h7M18 13v8M14 17h8", 2f)),
    PLAYED(IconPart(circle(12f, 12f, 9f), 2f), IconPart("M7.5 12l3 3 6-6", 2f)),
    STAR(IconPart("M12 3.5l2.6 5.4 5.9.8-4.3 4.1 1 5.8L12 16.8 6.8 19.6l1-5.8L3.5 9.7l5.9-.8z", 2f)),
    SLEEP(IconPart("M19.5 14.5A8 8 0 0 1 9.5 4.5a8 8 0 1 0 10 10z", 1.75f)),
    DOWNLOADED(IconPart("M12 4v11M7 10l5 5 5-5M5 20h14", 2.25f)),
    CHECK(IconPart("M5 12l5 5 9-10", 2.25f)),
    CHEVRON_DOWN(IconPart("M6 9l6 6 6-6", 2f)),
    ADD(IconPart("M12 5v14M5 12h14", 2.5f)),
    MOVE_UP(IconPart("M12 19V5M6 11l6-6 6 6", 2f)),
    MOVE_DOWN(IconPart("M12 5v14M6 13l6 6 6-6", 2f)),
    MOVE_TOP(IconPart("M5 4h14M12 20V9M7 14l5-5 5 5", 2f)),

    // The "15" inside these is drawn as text over the ring, as in the comps.
    SKIP_BACK_RING(IconPart("M4.5 12a7.5 7.5 0 1 0 2.4-5.5", 1.4f), IconPart("M4 3.5v4h4", 1.4f)),
    SKIP_FORWARD_RING(IconPart("M19.5 12a7.5 7.5 0 1 1-2.4-5.5", 1.4f), IconPart("M20 3.5v4h-4", 1.4f)),
    ;

    internal val vector: ImageVector by lazy {
        val builder = ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        parts.forEach { part ->
            // Drawn black and tinted when shown, so one vector serves both themes.
            builder.addPath(
                pathData = addPathNodes(part.d),
                fill = if (part.stroke == null) SolidColor(Color.Black) else null,
                stroke = part.stroke?.let { SolidColor(Color.Black) },
                strokeLineWidth = part.stroke ?: 0f,
            )
        }
        builder.build()
    }
}

/** An icon at [sizePx] LP3 px, in the theme's content colour unless [tint] says otherwise. */
@Composable
fun SlowIcon(
    icon: SlowIcons,
    sizePx: Int,
    modifier: Modifier = Modifier,
    tint: Color = LightThemeTokens.colors.content,
    contentDescription: String? = null,
) {
    Image(
        imageVector = icon.vector,
        contentDescription = contentDescription,
        modifier = modifier.size(sizePx.lp3Dp()),
        colorFilter = ColorFilter.tint(tint),
    )
}
