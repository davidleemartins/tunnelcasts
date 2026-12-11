package com.jomurgel.pocketcasts.ui.theme

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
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
// narrower screen rather than everything shrinking to fit its width.
private const val LP3_HEIGHT_PX = 1240f

/**
 * The height the tool actually draws into, in dp. screenHeightDp leaves out
 * system bars even when they're hidden, and the tool draws under them: on a
 * 1240 px screen that keeps bars for 216 px, everything came out at 83%.
 */
@Composable
private fun windowHeightDp(): Float {
    val heightPx = LocalWindowInfo.current.containerSize.height
    if (heightPx == 0) return LocalConfiguration.current.screenHeightDp.toFloat()
    return heightPx / LocalDensity.current.density
}

@Composable
fun Number.lp3Dp(): Dp = (toFloat() * windowHeightDp() / LP3_HEIGHT_PX).dp

@Composable
fun Number.lp3Sp(): TextUnit = (toFloat() * windowHeightDp() / LP3_HEIGHT_PX).sp

/**
 * The comps' type, in LP3 px. Each size is one of the SDK's own (comp px x
 * 600/1240): DISPLAY is heading, MENU, INPUT and PILL subheading, TITLE and CONTROL paragraph,
 * INTRO paragraphWide, META, CAPTION, BYLINE, LABEL, ACTION, COUNT and BADGE_LARGE detail, BUTTON, SKIP, FINE
 * and BADGE superfine. BADGE_SMALL, the player's queue count, is smaller than any SDK size. Weights
 * and tracking come from the comps, except DISPLAY: the comps set it Light, but LightOS
 * sets its headings Regular, and Light read too thin. SHOW_TITLE is a step down from DISPLAY,
 * tighter, so a show's name can wrap to two lines beside its cover without towering over it.
 */
enum class SlowStyle(
    val sizePx: Int,
    val lineHeightPx: Int,
    val weight: FontWeight,
    val trackingEm: Float = 0f,
) {
    DISPLAY(79, 106, FontWeight.Normal),
    SHOW_TITLE(70, 77, FontWeight.Normal),
    MENU(62, 78, FontWeight.Normal, 0.03f),
    INPUT(62, 78, FontWeight.Normal),
    PILL(62, 68, FontWeight.Medium, 0.15f),
    TITLE(51, 63, FontWeight.Normal),
    INTRO(52, 67, FontWeight.Normal, 0.02f),
    CONTROL(51, 63, FontWeight.Medium, 0.03f),
    META(41, 60, FontWeight.Normal),
    CAPTION(41, 50, FontWeight.Normal),
    BYLINE(41, 56, FontWeight.Normal),
    LABEL(41, 60, FontWeight.Normal, 0.03f),
    ACTION(41, 60, FontWeight.Medium, 0.15f),
    COUNT(41, 60, FontWeight.Medium),
    BUTTON(33, 40, FontWeight.Medium, 0.08f),
    SKIP(33, 40, FontWeight.Medium),
    FINE(33, 40, FontWeight.Normal),
    BADGE(33, 40, FontWeight.Bold),
    BADGE_SMALL(27, 33, FontWeight.Bold),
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

/** Styled text (bold or italic runs) in one of the comps' styles. */
@Composable
fun SlowText(
    text: AnnotatedString,
    style: SlowStyle,
    modifier: Modifier = Modifier,
    secondary: Boolean = false,
    align: TextAlign? = null,
) {
    val colors = LightThemeTokens.colors
    Text(
        text = text,
        modifier = modifier,
        color = if (secondary) colors.contentSecondary else colors.content,
        style = style.textStyle(),
        textAlign = align,
    )
}

/**
 * Text in one of the comps' styles. [secondary] is the theme's lighter content colour.
 * [trimmed] fits the line box to the type itself, for text centred inside a shape.
 */
@Composable
fun SlowText(
    text: String,
    style: SlowStyle,
    modifier: Modifier = Modifier,
    secondary: Boolean = false,
    color: Color? = null,
    maxLines: Int = Int.MAX_VALUE,
    align: TextAlign? = null,
    trimmed: Boolean = false,
) {
    val colors = LightThemeTokens.colors
    val base = style.textStyle()
    Text(
        text = text,
        modifier = modifier,
        color = color ?: if (secondary) colors.contentSecondary else colors.content,
        style = if (trimmed) base.trimmedToType() else base,
        textAlign = align,
        maxLines = maxLines,
        overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
}

private fun TextStyle.trimmedToType(): TextStyle = copy(
    lineHeight = fontSize,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)
