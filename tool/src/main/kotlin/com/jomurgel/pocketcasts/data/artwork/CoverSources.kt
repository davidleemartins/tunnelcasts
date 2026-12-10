package com.jomurgel.pocketcasts.data.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import com.jomurgel.pocketcasts.data.fileStem
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException

/** Pocket Casts' public cover server: one 480 px webp per show, about 35 KB. */
class HttpCoverFetcher(
    private val client: HttpClient,
    private val baseUrl: String = "https://static.pocketcasts.com/discover/images/webp/480",
) : CoverFetcher {

    override suspend fun fetch(podcastUuid: String, etag: String?): CoverResponse {
        val response = try {
            client.get("$baseUrl/${podcastUuid.encodeURLPathPart()}.webp") {
                etag?.let { header(HttpHeaders.IfNoneMatch, it) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw IOException("Cover request failed", error)
        }
        return when {
            response.status == HttpStatusCode.NotModified -> CoverResponse.NotModified
            response.status == HttpStatusCode.NotFound -> CoverResponse.NoCover
            response.status.isSuccess() -> CoverResponse.Fetched(response.readRawBytes(), response.headers[HttpHeaders.ETag])
            else -> throw IOException("Cover server answered ${response.status.value}")
        }
    }
}

/**
 * Covers as files: the original as downloaded, kept so a change of artwork
 * mode needs no new fetch, and the two converted sizes.
 */
class FileCoverFiles(private val dir: File) : CoverFiles {

    private fun file(podcastUuid: String, suffix: String) = File(dir, "${podcastUuid.fileStem()}-$suffix")

    // No extension on the converted sizes: they're PNG or WebP by cover, and the decoder reads either.
    override fun has(podcastUuid: String) = file(podcastUuid, "${CoverSize.SMALL.px}").exists()

    override fun path(podcastUuid: String, size: CoverSize): String = file(podcastUuid, "${size.px}").path

    override fun writeSource(podcastUuid: String, bytes: ByteArray) = write(file(podcastUuid, SOURCE), bytes)

    override fun readSource(podcastUuid: String): ByteArray? = file(podcastUuid, SOURCE).takeIf { it.exists() }?.readBytes()

    override fun writeCover(podcastUuid: String, size: CoverSize, png: ByteArray) =
        write(file(podcastUuid, "${size.px}"), png)

    override fun delete(podcastUuid: String) {
        listOf(SOURCE, "${CoverSize.SMALL.px}", "${CoverSize.LARGE.px}").forEach { file(podcastUuid, it).delete() }
    }

    override fun deleteAll() {
        dir.listFiles()?.forEach { it.delete() }
    }

    override fun bytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0

    // Written aside and renamed, so a cover being read is never half written.
    private fun write(target: File, bytes: ByteArray) {
        dir.mkdirs()
        val partial = File(dir, "${target.name}.part")
        partial.writeBytes(bytes)
        if (!partial.renameTo(target)) {
            partial.delete()
            throw IOException("Couldn't save ${target.name}")
        }
    }

    private companion object {
        const val SOURCE = "src.webp"
    }
}

/**
 * Two-tone covers stay exact PNGs, which are tiny for flat colour. Gray ones
 * go to lossy WebP: as PNG a 480 px photo is about 75 KB, as WebP a fraction.
 */
object BitmapCoverEncoder : CoverEncoder {

    override fun encode(image: GrayImage): ByteArray {
        if (image.blackAndWhite) return GrayPng.encode(image)
        val colours = IntArray(image.pixels.size) { i ->
            val v = image.pixels[i].coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bitmap = Bitmap.createBitmap(colours, image.size, image.size, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, WEBP_QUALITY, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    private const val WEBP_QUALITY = 80
}

/** Android's decoder, cropped to the middle square and scaled to [size]. */
object BitmapCoverDecoder : CoverDecoder {

    override fun decode(bytes: ByteArray, size: Int): IntArray? {
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val edge = minOf(decoded.width, decoded.height)
        val square = Bitmap.createBitmap(decoded, (decoded.width - edge) / 2, (decoded.height - edge) / 2, edge, edge)
        val scaled = if (edge == size) square else square.scale(size, size)
        val pixels = IntArray(size * size)
        scaled.getPixels(pixels, 0, size, 0, 0, size, size)
        listOf(decoded, square, scaled).distinct().forEach { it.recycle() }
        return pixels
    }
}
