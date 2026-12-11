package com.jomurgel.pocketcasts.playback

import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.isDownloaded
import com.thelightphone.sdk.audio.LightAudioSource
import java.io.File

// Tunnelcasts: a show set to download through the tunnel never streams directly. Its episodes
// play only from a finished download. Slowcast's player calls in here with one line each, so
// upstream changes to the player merge cleanly.

internal const val TUNNEL_PLAY_AFTER_DOWNLOAD =
    "This show downloads through the tunnel, so it plays only after it's downloaded. Download it first."

/**
 * Stands in for the episode's web address when the show is set to download through the tunnel
 * and the episode isn't downloaded yet. It names a file that can't exist, so the player stops
 * with an error instead of fetching anything. When the download lands, the player swaps to the
 * real file, the same way it does for any episode downloaded while it's queued.
 */
internal val NOT_DOWNLOADED_SOURCE = LightAudioSource.FileSource(File("/dev/null/tunnelcasts-not-downloaded"))

/** True when [podcastUuid] must not stream. If the setting can't be read, it can't stream either. */
internal suspend fun tunnelBlocksStreaming(podcastUuid: String, noDirectStream: suspend (String) -> Boolean): Boolean =
    try {
        noDirectStream(podcastUuid)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        true
    }

/** The source to use in place of streaming, or null to stream as Slowcast does. */
internal suspend fun tunnelSourceInsteadOfStream(
    podcastUuid: String,
    noDirectStream: suspend (String) -> Boolean,
): LightAudioSource? = if (tunnelBlocksStreaming(podcastUuid, noDirectStream)) NOT_DOWNLOADED_SOURCE else null

/**
 * True when [episode] isn't downloaded and its show downloads through the tunnel. Slowcast's
 * mobile data prompt asks before streaming, but this episode won't stream whatever the answer,
 * so the play buttons skip the prompt for it and say why it can't play instead.
 */
internal suspend fun PlaybackController.tunnelWontStream(episode: EpisodeEntity?): Boolean =
    episode != null && !episode.isDownloaded && tunnelBlocksStreaming(episode.podcastUuid, noDirectStream)
