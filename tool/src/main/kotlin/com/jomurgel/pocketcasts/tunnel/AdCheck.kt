package com.jomurgel.pocketcasts.tunnel

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.URI

/** What the ad check found for one download. */
enum class AdResult { HAS_ADS, AD_FREE, NOT_CHECKED }

/**
 * The outcome of one ad check. [fileMs] is the downloaded file's length and [listedMs] the length
 * the host lists for the episode, when they're known. [reason] says why it wasn't checked.
 */
data class AdCheckRecord(
    val result: AdResult,
    val fileMs: Long? = null,
    val listedMs: Long? = null,
    val reason: String? = null,
) {
    /** One line for the settings store. Only our own wording and numbers. */
    fun encode(): String = listOf(result.name, fileMs?.toString().orEmpty(), listedMs?.toString().orEmpty(), reason.orEmpty())
        .joinToString("|")

    companion object {
        fun decode(text: String): AdCheckRecord? {
            val parts = text.split("|", limit = 4)
            if (parts.size != 4) return null
            val result = AdResult.entries.firstOrNull { it.name == parts[0] } ?: return null
            return AdCheckRecord(result, parts[1].toLongOrNull(), parts[2].toLongOrNull(), parts[3].ifEmpty { null })
        }
    }
}

/**
 * After a tunnel download: compares the file's length with the length Spreaker lists for the
 * episode. Ads stitched into the file make it longer than the episode itself, so a file more
 * than [MARGIN_MS] longer is marked as having ads.
 *
 * Asking Spreaker for the length goes through the tunnel too, in a session of its own after the
 * download's, so Spreaker sees the VPN server's address, not yours. It's HTTPS with normal
 * certificate checks, and it sends nothing but the episode's number.
 */
class AdCheck(
    /** The length Spreaker lists for an episode, in milliseconds, or null if it has none. */
    private val listedDurationMs: suspend (episodeId: String) -> Long?,
    /** The downloaded file's length in milliseconds, or null if it can't be read. */
    private val fileDurationMs: suspend (File) -> Long?,
    /** Saves the outcome for an episode, or clears it with null. */
    private val record: suspend (episodeUuid: String, AdCheckRecord?) -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** Checks [file], downloaded for [episodeUuid] through [addresses] (final one first), and records the outcome. */
    suspend fun run(episodeUuid: String, addresses: List<String>, file: File): AdCheckRecord {
        val outcome = check(addresses, file)
        log(
            "Ad check for episode $episodeUuid: file ${outcome.fileMs ?: "?"} ms, listed ${outcome.listedMs ?: "?"} ms, " +
                "${outcome.result}" + (outcome.reason?.let { " ($it)" } ?: ""),
        )
        record(episodeUuid, outcome)
        return outcome
    }

    /** Forgets the outcome for [episodeUuid], when it's about to be downloaded again. */
    suspend fun clear(episodeUuid: String) = record(episodeUuid, null)

    private suspend fun check(addresses: List<String>, file: File): AdCheckRecord {
        val id = spreakerEpisodeId(addresses)
            ?: return AdCheckRecord(AdResult.NOT_CHECKED, reason = "not a Spreaker episode")
        val listed = try {
            listedDurationMs(id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return AdCheckRecord(AdResult.NOT_CHECKED, reason = "couldn't get the listed length")
        } ?: return AdCheckRecord(AdResult.NOT_CHECKED, reason = "no listed length")
        val measured = try {
            fileDurationMs(file)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return AdCheckRecord(AdResult.NOT_CHECKED, listedMs = listed, reason = "couldn't read the file's length")
        return AdCheckRecord(compare(measured, listed), measured, listed)
    }

    companion object {
        /** How much longer than the listed length a file can be and still count as ad-free. */
        const val MARGIN_MS = 5_000L

        /** More than [MARGIN_MS] longer than listed means ads. Exactly the margin, or shorter, doesn't. */
        fun compare(fileMs: Long, listedMs: Long): AdResult =
            if (fileMs - listedMs > MARGIN_MS) AdResult.HAS_ADS else AdResult.AD_FREE

        // Spreaker's own audio addresses: api.spreaker.com/download/episode/ID/..., /episode/ID,
        // and /v2/episodes/ID/download.mp3 (or play.mp3). A tracking prefix can put one inside
        // another address, so it's matched anywhere after a host boundary.
        private val SPREAKER_EPISODE =
            Regex("""(?:^|[/.@])spreaker\.com/(?:download/episode|episode|v2/episodes)/(\d+)(?=[/?#.]|$)""", RegexOption.IGNORE_CASE)

        /** The Spreaker episode number in [url], or null if it isn't a Spreaker episode address. */
        fun spreakerEpisodeId(url: String): String? {
            val withoutScheme = url.substringAfter("://", url)
            return SPREAKER_EPISODE.find(withoutScheme)?.groupValues?.get(1)
        }

        /**
         * The episode number from the final address after redirects, or, if that one has none
         * (a CDN address, say), from the closest address before it.
         */
        fun spreakerEpisodeId(addresses: List<String>): String? = addresses.firstNotNullOfOrNull(::spreakerEpisodeId)

        /** Reads `response.episode.duration` (milliseconds) from Spreaker's episode answer. */
        fun parseListedDuration(body: String): Long? {
            val root = Json.parseToJsonElement(body) as? JsonObject ?: return null
            val episode = (root["response"] as? JsonObject)?.get("episode") as? JsonObject ?: return null
            return (episode["duration"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        }

        /** The address of Spreaker's answer for episode [id]. Digits only. */
        fun spreakerEpisodeUrl(id: String): String {
            require(id.isNotEmpty() && id.all { it in '0'..'9' })
            return URI("https", "api.spreaker.com", "/v2/episodes/$id", null).toString()
        }

        /**
         * Spreaker's episode API, asked through the tunnel with a config from [loadConfig]. With
         * no config, or if the tunnel doesn't connect, the lookup fails and the episode is marked
         * "not checked". It's never asked any other way.
         */
        fun spreakerListedDurationThroughTunnel(
            userAgent: String?,
            loadConfig: suspend () -> WgConfig?,
            get: suspend (WgConfig, String, String?) -> String = { config, url, agent -> Tunnel.get(config, url, agent) },
        ): suspend (String) -> Long? = { id ->
            val url = spreakerEpisodeUrl(id)
            val config = loadConfig() ?: throw java.io.IOException("no tunnel config")
            try {
                parseListedDuration(get(config, url, userAgent))
            } finally {
                config.wipe()
            }
        }
    }
}
