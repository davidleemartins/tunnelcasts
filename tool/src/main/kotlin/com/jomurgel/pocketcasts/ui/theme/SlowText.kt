package com.jomurgel.pocketcasts.ui.theme

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.thelightphone.sdk.ui.LightThemeTokens

// The comps are drawn at the LP3's full 1080x1240. Lengths scale by screen
// height, as the SDK scales its type, so the Flip gets the same sizes on a
// narrower screen rather than everything shrinking to fit its width. This
// reads screenHeightDp, as the SDK's own type scaling does, so spacing and
// the SDK's text can't drift apart; lint's window-size suggestion would.
private const val LP3_HEIGHT_PX = 1240f

@Composable
fun Number.lp3Dp(): Dp = (toFloat() * LocalConfiguration.current.screenHeightDp / LP3_HEIGHT_PX).dp

@Composable
fun Number.lp3Sp(): TextUnit = (toFloat() * LocalConfiguration.current.screenHeightDp / LP3_HEIGHT_PX).sp

/**
 * The comps' type, in LP3 px. Each size is one of the SDK's own (comp px x
 * 600/1240): DISPLAY is heading, MENU and PILL subheading, TITLE and CONTROL paragraph, META,
 * LABEL, ACTION, COUNT and BADGE_LARGE detail, BUTTON, FINE and BADGE superfine. Weights
 * and tracking come from the comps.
 */
enum class SlowStyle(
    val sizePx: Int,
    val lineHeightPx: Int,
    val weight: FontWeight,
    val trackingEm: Float = 0f,
) {
    DISPLAY(79, 106, FontWeight.Light),
    MENU(62, 78, FontWeight.Normal, 0.03f),
    PILL(62, 68, FontWeight.Medium, 0.15f),
    TITLE(51, 63, FontWeight.Normal),
    CONTROL(51, 63, FontWeight.Medium, 0.03f),
    META(41, 60, FontWeight.Normal),
    LABEL(41, 60, FontWeight.Normal, 0.03f),
    ACTION(41, 60, FontWeight.Medium, 0.15f),
    COUNT(41, 60, FontWeight.Medium),
    BUTTON(33, 40, FontWeight.Medium, 0.08f),
    FINE(33, 40, FontWeight.Normal),
    BADGE(33, 40, FontWeight.Bold),
    BADGE_LARGE(41, 50, FontWeight.Bold),
}

@Composable
fun SlowStyle.textStyle(): TextStyle = TextStyle(
    fontFamily = LightThemeTokens.typography.copy.fontFamily,
    fontSize = sizePx.lp3Sp(),
    lineHeight = lineHeightPx.lp3Sp(),
    fontWeight = weight,
    letterSpacing = trackingEm.em,
)

/** Text in one of the comps' styles. [secondary] is the theme's lighter content colour. */
@Composable
fun SlowText(
    text: String,
    style: SlowStyle,
    modifier: Modifier = Modifier,
    secondary: Boolean = false,
    color: Color? = null,
    maxLines: Int = Int.MAX_VALUE,
    align: TextAlign? = null,
) {
    val colors = LightThemeTokens.colors
    Text(
        text = text,
        modifier = modifier,
        color = color ?: if (secondary) colors.contentSecondary else colors.content,
        style = style.textStyle(),
        textAlign = align,
        maxLines = maxLines,
        overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
}
