package com.jomurgel.pocketcasts.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.em
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.artwork.CoverPattern
import com.jomurgel.pocketcasts.data.artwork.CoverSize
import com.jomurgel.pocketcasts.data.artwork.coverInitials
import com.jomurgel.pocketcasts.data.artwork.coverPattern
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Decoded covers in memory, capped by their size in bytes. RGB_565 at 240 px
 * is about 115 KB, so 16 MB holds a whole small grid of 115 shows with room
 * for the large covers on the screens around it.
 */
private object CoverCache {
    private const val MAX_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 2
    }

    fun get(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }
}

private const val FADE_MS = 150

// Two at a time: decoding is quick, and more would only compete with scrolling.
@OptIn(ExperimentalCoroutinesApi::class)
private val decoding = Dispatchers.IO.limitedParallelism(2)

private fun decodeCover(path: String): ImageBitmap? {
    val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
    return BitmapFactory.decodeFile(path, options)?.asImageBitmap()
}

/**
 * A show's cover. While a saved cover loads the tile is empty, just its
 * ring, and the cover fades in over it; one already in memory shows at once.
 * The patterned placeholder is only for a show with no cover on the phone
 * (it has none, or it hasn't been fetched yet), so loading never flashes
 * the pattern before the art. Nothing shifts when the cover arrives.
 */
@Composable
fun CoverImage(
    artwork: ArtworkRepository,
    podcastUuid: String,
    title: String,
    size: CoverSize,
    modifier: Modifier = Modifier,
) {
    // Only this show's entry, so another cover arriving doesn't redraw every tile on screen.
    val version by remember(podcastUuid) {
        artwork.versions.map { it[podcastUuid] ?: 0 }.distinctUntilChanged()
    }.collectAsState(initial = artwork.versions.value[podcastUuid] ?: 0)
    val key = "$podcastUuid-${size.px}-$version"
    var bitmap by remember(key) { mutableStateOf(CoverCache.get(key)) }
    var noCover by remember(key) { mutableStateOf(false) }
    val shownAlpha = remember(key) { Animatable(if (bitmap != null) 1f else 0f) }
    LaunchedEffect(key) {
        if (bitmap != null) return@LaunchedEffect
        val path = withContext(decoding) { artwork.path(podcastUuid, size) }
        if (path == null) {
            noCover = true
            artwork.request(podcastUuid)
            return@LaunchedEffect
        }
        val decoded = withContext(decoding) { decodeCover(path) }
        if (decoded == null) {
            noCover = true
            return@LaunchedEffect
        }
        CoverCache.put(key, decoded)
        bitmap = decoded
        shownAlpha.animateTo(1f, tween(FADE_MS))
    }
    val ring = LightThemeTokens.colors.contentSecondary
    val ringWidth = 3.lp3Dp()
    Box(modifier.drawWithContent { drawContent(); drawRing(ring, ringWidth.toPx()) }) {
        val shown = bitmap
        when {
            shown != null -> Image(
                shown,
                contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = shownAlpha.value },
                contentScale = ContentScale.Crop,
            )
            noCover -> PlaceholderCover(title, Modifier.fillMaxSize())
        }
    }
}

/**
 * A show without a cover: its initials on one of four 1-bit patterns, chosen
 * from its title so it's the same every time. Always black and white, in
 * either theme, and drawn rather than stored.
 */
@Composable
fun PlaceholderCover(title: String, modifier: Modifier = Modifier) {
    val pattern = remember(title) { coverPattern(title) }
    val initials = remember(title) { coverInitials(title) }
    val cell = 16.lp3Dp()
    val line = 4.lp3Dp()
    val period = 14.lp3Dp()
    BoxWithConstraints(modifier.background(Color.Black).patterned(pattern, cell, line, period)) {
        val fontSize = with(LocalDensity.current) { (maxWidth * INITIALS_SHARE).toSp() }
        Text(
            text = initials,
            color = Color.White,
            style = TextStyle(
                fontFamily = LightThemeTokens.typography.copy.fontFamily,
                fontSize = fontSize,
                lineHeight = fontSize,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.02.em,
            ),
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.Center)
                .background(Color.Black)
                .padding(horizontal = maxWidth * INITIALS_SHARE * 0.19f, vertical = maxWidth * INITIALS_SHARE * 0.13f),
        )
    }
}

// The initials are about 27% of the tile's edge: 62 px on a small-grid tile, 124 on a large one.
private const val INITIALS_SHARE = 0.27f

/** The pattern is built once per size as a single path, so a grid of placeholders stays cheap to draw. */
private fun Modifier.patterned(pattern: CoverPattern, cell: Dp, line: Dp, period: Dp) = drawWithCache {
    val path = Path()
    val w = size.width
    val h = size.height
    when (pattern) {
        CoverPattern.DOTS -> {
            val step = cell.toPx()
            // The comp's radial gradient stops at 22% of the half-diagonal.
            val radius = step * 0.22f * sqrt(2f) / 2
            var y = step / 2
            while (y < h + step) {
                var x = step / 2
                while (x < w + step) {
                    path.addOval(Rect(Offset(x, y), radius))
                    x += step
                }
                y += step
            }
        }
        CoverPattern.HORIZONTAL -> {
            var y = 0f
            while (y < h) {
                path.addRect(Rect(0f, y, w, y + line.toPx()))
                y += period.toPx()
            }
        }
        CoverPattern.VERTICAL -> {
            var x = 0f
            while (x < w) {
                path.addRect(Rect(x, 0f, x + line.toPx(), h))
                x += period.toPx()
            }
        }
        CoverPattern.DIAGONAL -> {
            // Stripes running top left to bottom right, spaced along the 45° normal.
            val stripe = line.toPx() * sqrt(2f)
            val step = period.toPx() * sqrt(2f)
            var start = -h
            while (start < w) {
                path.moveTo(start, 0f)
                path.lineTo(start + stripe, 0f)
                path.lineTo(start + stripe + h, h)
                path.lineTo(start + h, h)
                path.close()
                start += step
            }
        }
    }
    onDrawBehind {
        clipRect { drawPath(path, Color.White) }
    }
}

/** A ring around the cover, outside it, so it takes from the gutter rather than the art. */
private fun DrawScope.drawRing(color: Color, width: Float) {
    drawRect(
        color = color,
        topLeft = Offset(-width / 2, -width / 2),
        size = Size(size.width + width, size.height + width),
        style = Stroke(width),
    )
}
