package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.ArtworkMode
import com.jomurgel.pocketcasts.data.artwork.CoverConverter
import com.jomurgel.pocketcasts.data.artwork.GrayImage
import com.jomurgel.pocketcasts.data.artwork.GrayPng
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val SIZE = 48

private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

/** A red square on a white background, like a simple type cover. */
private fun logoOnWhite() = IntArray(SIZE * SIZE) { i ->
    val x = i % SIZE
    val y = i / SIZE
    if (x in 14..33 && y in 14..33) rgb(200, 20, 30) else rgb(255, 255, 255)
}

/** A smooth diagonal blend of colours, like a photo. */
private fun gradient() = IntArray(SIZE * SIZE) { i ->
    val x = i % SIZE
    val y = i / SIZE
    rgb(40 + x * 3, 30 + y * 2, 90 + (x + y))
}

private fun GrayImage.at(x: Int, y: Int) = pixels[y * size + x]

class CoverConverterTest {

    @Test
    fun `a logo on white comes out pure black and white, the background turned black`() {
        val out = CoverConverter.convert(logoOnWhite(), SIZE, ArtworkMode.AUTO)

        assertEquals(setOf(0, 255), out.pixels.toSet())
        assertTrue(out.blackAndWhite)
        assertEquals(0, out.at(0, 0))
        assertEquals(0, out.at(SIZE - 1, SIZE - 1))
        assertEquals(255, out.at(SIZE / 2, SIZE / 2))
    }

    @Test
    fun `a photo comes out in shades of gray`() {
        val out = CoverConverter.convert(gradient(), SIZE, ArtworkMode.AUTO)

        assertTrue(out.pixels.toSet().size > 20, "expected many gray levels, got ${out.pixels.toSet().size}")
        assertFalse(out.blackAndWhite)
        assertTrue(out.pixels.all { it in 0..255 })
    }

    @Test
    fun `a mostly light two-tone cover is flipped to light on dark`() {
        // Dark type on a pale page whose edge isn't a clean white frame.
        val page = IntArray(SIZE * SIZE) { i ->
            val x = i % SIZE
            val y = i / SIZE
            when {
                y in 20..27 && x in 6..41 -> rgb(20, 20, 20)
                (x + y) % 9 == 0 -> rgb(150, 150, 150)
                else -> rgb(215, 215, 215)
            }
        }
        val out = CoverConverter.convert(page, SIZE, ArtworkMode.BLACK_WHITE)

        assertTrue(out.pixels.count { it >= 128 } < out.pixels.size * 0.6)
        assertEquals(255, out.at(SIZE / 2, 24))
    }

    @Test
    fun `a light photo stays a positive, never a negative`() {
        val bright = IntArray(SIZE * SIZE) { i -> rgb(150 + (i % SIZE) * 2, 160 + (i / SIZE), 170) }
        val out = CoverConverter.convert(bright, SIZE, ArtworkMode.GRAYSCALE)

        assertTrue(out.at(SIZE - 2, SIZE / 2) > out.at(1, SIZE / 2), "brighter in should stay brighter out")
    }

    @Test
    fun `the per-show setting overrides the guess`() {
        val forcedBw = CoverConverter.convert(gradient(), SIZE, ArtworkMode.BLACK_WHITE)
        assertEquals(setOf(0, 255), forcedBw.pixels.toSet())

        val forcedGray = CoverConverter.convert(logoOnWhite(), SIZE, ArtworkMode.GRAYSCALE)
        assertTrue(forcedGray.pixels.toSet().any { it != 0 && it != 255 })
    }

    @Test
    fun `halving gives the small size from the large`() {
        val large = CoverConverter.convert(IntArray(480 * 480) { rgb(10, 10, 10) }, 480, ArtworkMode.AUTO)
        val small = CoverConverter.halve(large)
        assertEquals(480, large.size)
        assertEquals(240, small.size)
        assertEquals(240 * 240, small.pixels.size)
    }

    @Test
    fun `a white band that only touches the edge keeps its colour`() {
        // Dark cover with a white stripe running off the top: the edge is mostly dark, so it's not a frame.
        val cover = IntArray(SIZE * SIZE) { i ->
            val x = i % SIZE
            if (x in 20..27) rgb(255, 255, 255) else rgb(20, 20, 20)
        }
        val out = CoverConverter.convert(cover, SIZE, ArtworkMode.AUTO)
        assertEquals(255, out.at(24, 0))
        assertEquals(0, out.at(0, 0))
    }
}

class GrayPngTest {

    /** Reads back what GrayPng writes: chunk by chunk, checking each CRC, then the inflated rows. */
    private fun readGrayPng(png: ByteArray): Triple<Int, ByteArray, IntArray> {
        val buffer = ByteBuffer.wrap(png)
        buffer.position(8)
        var header = ByteArray(0)
        var data = ByteArray(0)
        while (buffer.hasRemaining()) {
            val length = buffer.int
            val type = ByteArray(4).also { buffer.get(it) }
            val body = ByteArray(length).also { buffer.get(it) }
            val crc = buffer.int
            val expected = CRC32().apply { update(type); update(body) }.value.toInt()
            assertEquals(expected, crc, "CRC of ${String(type)}")
            when (String(type)) {
                "IHDR" -> header = body
                "IDAT" -> data += body
            }
        }
        val size = ByteBuffer.wrap(header).int
        val inflater = Inflater().apply { setInput(data) }
        val raw = ByteArray((size + 1) * size)
        inflater.inflate(raw)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val filter = raw[y * (size + 1)].toInt()
            for (x in 0 until size) {
                val left = if (x > 0) pixels[y * size + x - 1] else 0
                val up = if (y > 0) pixels[(y - 1) * size + x] else 0
                val upLeft = if (x > 0 && y > 0) pixels[(y - 1) * size + x - 1] else 0
                val predicted = when (filter) {
                    1 -> left
                    2 -> up
                    3 -> (left + up) / 2
                    4 -> {
                        val p = left + up - upLeft
                        val a = kotlin.math.abs(p - left)
                        val b = kotlin.math.abs(p - up)
                        val c = kotlin.math.abs(p - upLeft)
                        if (a <= b && a <= c) left else if (b <= c) up else upLeft
                    }
                    else -> 0
                }
                pixels[y * size + x] = ((raw[y * (size + 1) + 1 + x].toInt() and 0xFF) + predicted) and 0xFF
            }
        }
        return Triple(size, header, pixels)
    }

    @Test
    fun `writes an 8-bit grayscale PNG that reads back the same`() {
        val image = GrayImage(4, intArrayOf(0, 64, 128, 255, 255, 128, 64, 0, 10, 20, 30, 40, 200, 210, 220, 230))
        val png = GrayPng.encode(image)

        assertEquals(listOf(0x89, 0x50, 0x4E, 0x47), png.take(4).map { it.toInt() and 0xFF })
        val (size, header, pixels) = readGrayPng(png)
        assertEquals(4, size)
        assertEquals(8, header[8].toInt(), "bit depth")
        assertEquals(0, header[9].toInt(), "grayscale")
        assertEquals(image.pixels.toList(), pixels.toList())
    }

    @Test
    fun `a filtered photo reads back exactly`() {
        val photo = CoverConverter.convert(gradient(), SIZE, ArtworkMode.GRAYSCALE)
        val (_, _, pixels) = readGrayPng(GrayPng.encode(photo))
        assertEquals(photo.pixels.toList(), pixels.toList())
    }
}
