package com.jomurgel.pocketcasts.data.artwork

import com.jomurgel.pocketcasts.data.ArtworkMode

/**
 * A square of 8-bit gray levels, row by row, 0 black to 255 white.
 * [blackAndWhite] says it was made as a two-tone cover, worth keeping exact.
 */
class GrayImage(val size: Int, val pixels: IntArray, val blackAndWhite: Boolean = false) {
    init {
        require(pixels.size == size * size) { "expected ${size * size} pixels, got ${pixels.size}" }
    }
}

/**
 * Turns a cover into something that reads on a black-and-white phone. Pure
 * Kotlin over packed ARGB pixels, so it runs (and is tested) without Android.
 *
 * Logos and type covers become pure black and white; photos become gray.
 * A light two-tone cover is flipped to light on dark, and a white frame
 * around any cover turns black, so a screen of covers stays mostly black
 * like the rest of the tool.
 */
object CoverConverter {

    /** [argb] is a [size] x [size] square, as Android's getPixels returns it. */
    fun convert(argb: IntArray, size: Int, mode: ArtworkMode): GrayImage {
        require(argb.size == size * size) { "expected ${size * size} pixels, got ${argb.size}" }
        val luma = IntArray(argb.size) { luminance(argb[it]) }
        val blackAndWhite = when (mode) {
            ArtworkMode.BLACK_WHITE -> true
            ArtworkMode.GRAYSCALE -> false
            ArtworkMode.AUTO -> looksLikeGraphic(luma, size)
        }
        val gray = if (blackAndWhite) threshold(luma, otsu(luma)) else luma
        // Flipping a two-tone cover reads fine; flipping a photo makes a negative of it.
        if (blackAndWhite && lightShare(gray) > LIGHT_LIMIT) invert(gray)
        darkenLightFrame(gray, size)
        if (blackAndWhite && lightShare(gray) > LIGHT_LIMIT) invert(gray)
        return GrayImage(size, gray, blackAndWhite)
    }

    /** Half the size, each pixel the average of the four it replaces. */
    fun halve(image: GrayImage): GrayImage {
        val half = image.size / 2
        val src = image.pixels
        val out = IntArray(half * half) { i ->
            val x = (i % half) * 2
            val y = (i / half) * 2
            val row = y * image.size
            (src[row + x] + src[row + x + 1] + src[row + image.size + x] + src[row + image.size + x + 1] + 2) / 4
        }
        return GrayImage(half, out, image.blackAndWhite)
    }

    internal fun luminance(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 299 + g * 587 + b * 114 + 500) / 1000
    }

    /**
     * Flat colour and hard edges: few distinct levels of brightness, and
     * where neighbours differ at all, they mostly differ a lot. Photos have
     * many levels and soft transitions.
     */
    internal fun looksLikeGraphic(luma: IntArray, size: Int): Boolean {
        val bins = IntArray(LEVEL_BINS)
        luma.forEach { bins[it * LEVEL_BINS / 256]++ }
        val levels = bins.count { it > luma.size * LEVEL_SHARE }

        var soft = 0
        var hard = 0
        for (y in 0 until size) {
            for (x in 0 until size - 1) {
                val step = kotlin.math.abs(luma[y * size + x] - luma[y * size + x + 1])
                when {
                    step >= HARD_STEP -> hard++
                    step >= SOFT_STEP -> soft++
                }
            }
        }
        val edges = soft + hard
        val sharp = edges == 0 || hard.toFloat() / edges >= SHARP_SHARE
        return levels <= FEW_LEVELS || (levels <= SOME_LEVELS && sharp)
    }

    /** Otsu's method: the cut that best separates the histogram into two groups. */
    internal fun otsu(luma: IntArray): Int {
        val histogram = IntArray(256)
        luma.forEach { histogram[it]++ }
        val total = luma.size.toDouble()
        val sumAll = histogram.indices.sumOf { it.toDouble() * histogram[it] }
        var sumBelow = 0.0
        var weightBelow = 0.0
        var best = 0.0
        var cut = 127
        for (t in 0 until 256) {
            weightBelow += histogram[t]
            if (weightBelow == 0.0) continue
            val weightAbove = total - weightBelow
            if (weightAbove == 0.0) break
            sumBelow += t.toDouble() * histogram[t]
            val meanBelow = sumBelow / weightBelow
            val meanAbove = (sumAll - sumBelow) / weightAbove
            val between = weightBelow * weightAbove * (meanBelow - meanAbove) * (meanBelow - meanAbove)
            if (between > best) {
                best = between
                cut = t
            }
        }
        return cut
    }

    private fun threshold(luma: IntArray, cut: Int) = IntArray(luma.size) { if (luma[it] > cut) WHITE else BLACK }

    private fun lightShare(gray: IntArray): Float = gray.count { it >= MID }.toFloat() / gray.size

    private fun invert(gray: IntArray) {
        for (i in gray.indices) gray[i] = WHITE - gray[i]
    }

    /**
     * A white frame or backdrop around the art turns black. Only when most of
     * the edge is near white, so a light shape that merely touches the edge
     * keeps its colour.
     */
    private fun darkenLightFrame(gray: IntArray, size: Int) {
        val edge = buildList {
            for (i in 0 until size) {
                add(i)
                add((size - 1) * size + i)
                add(i * size)
                add(i * size + size - 1)
            }
        }.distinct()
        if (edge.count { gray[it] >= NEAR_WHITE }.toFloat() / edge.size < FRAME_SHARE) return

        val stack = ArrayDeque(edge.filter { gray[it] >= NEAR_WHITE })
        while (stack.isNotEmpty()) {
            val i = stack.removeLast()
            if (gray[i] < NEAR_WHITE) continue
            gray[i] = BLACK
            val x = i % size
            val y = i / size
            if (x > 0) stack.addLast(i - 1)
            if (x < size - 1) stack.addLast(i + 1)
            if (y > 0) stack.addLast(i - size)
            if (y < size - 1) stack.addLast(i + size)
        }
    }

    private const val BLACK = 0
    private const val WHITE = 255
    private const val MID = 128
    private const val NEAR_WHITE = 230

    // More than this much light and the cover is flipped to light-on-dark.
    private const val LIGHT_LIMIT = 0.6f

    // Share of the edge that has to be near white before it counts as a frame.
    private const val FRAME_SHARE = 0.7f

    private const val LEVEL_BINS = 32
    private const val LEVEL_SHARE = 0.005
    private const val FEW_LEVELS = 6
    private const val SOME_LEVELS = 12
    private const val SOFT_STEP = 8
    private const val HARD_STEP = 64
    private const val SHARP_SHARE = 0.5f
}
