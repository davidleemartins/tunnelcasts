package com.jomurgel.pocketcasts.data.artwork

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Writes an 8-bit grayscale PNG. Android only writes colour PNGs, three times
 * the data for the same gray picture, so covers are encoded here instead.
 */
object GrayPng {

    fun encode(image: GrayImage): ByteArray {
        val size = image.size
        val raw = ByteArray((size + 1) * size)
        val previous = IntArray(size)
        val current = IntArray(size)
        val candidate = ByteArray(size)
        val best = ByteArray(size)
        for (y in 0 until size) {
            for (x in 0 until size) current[x] = image.pixels[y * size + x].coerceIn(0, 255)
            // Each row picks whichever filter leaves the smallest numbers, the usual
            // rule of thumb; photos shrink by about half against no filter at all.
            var bestFilter = 0
            var bestScore = Long.MAX_VALUE
            for (filter in 0..4) {
                var score = 0L
                for (x in 0 until size) {
                    val left = if (x > 0) current[x - 1] else 0
                    val up = if (y > 0) previous[x] else 0
                    val upLeft = if (x > 0 && y > 0) previous[x - 1] else 0
                    val predicted = when (filter) {
                        1 -> left
                        2 -> up
                        3 -> (left + up) / 2
                        4 -> paeth(left, up, upLeft)
                        else -> 0
                    }
                    val value = (current[x] - predicted) and 0xFF
                    candidate[x] = value.toByte()
                    score += if (value < 128) value else 256 - value
                }
                if (score < bestScore) {
                    bestScore = score
                    bestFilter = filter
                    candidate.copyInto(best)
                }
            }
            raw[y * (size + 1)] = bestFilter.toByte()
            best.copyInto(raw, y * (size + 1) + 1)
            current.copyInto(previous)
        }
        val out = ByteArrayOutputStream()
        out.write(SIGNATURE)
        chunk(out, "IHDR", header(size))
        chunk(out, "IDAT", deflate(raw))
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun paeth(left: Int, up: Int, upLeft: Int): Int {
        val estimate = left + up - upLeft
        val toLeft = kotlin.math.abs(estimate - left)
        val toUp = kotlin.math.abs(estimate - up)
        val toUpLeft = kotlin.math.abs(estimate - upLeft)
        return when {
            toLeft <= toUp && toLeft <= toUpLeft -> left
            toUp <= toUpLeft -> up
            else -> upLeft
        }
    }

    private fun header(size: Int) = ByteArray(13).also {
        writeInt(it, 0, size)
        writeInt(it, 4, size)
        it[8] = 8 // bits per sample
        it[9] = 0 // grayscale
        // Compression, filter and interlace methods stay 0.
    }

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        deflater.end()
        return out.toByteArray()
    }

    private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val length = ByteArray(4).also { writeInt(it, 0, data.size) }
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }
        out.write(length)
        out.write(typeBytes)
        out.write(data)
        out.write(ByteArray(4).also { writeInt(it, 0, crc.value.toInt()) })
    }

    private fun writeInt(target: ByteArray, at: Int, value: Int) {
        target[at] = (value ushr 24).toByte()
        target[at + 1] = (value ushr 16).toByte()
        target[at + 2] = (value ushr 8).toByte()
        target[at + 3] = value.toByte()
    }

    private val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
}
