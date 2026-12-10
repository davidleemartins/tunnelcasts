package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.TunnelShows
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.playback.NowPlaying
import com.jomurgel.pocketcasts.tunnel.AdCheckRecord
import com.jomurgel.pocketcasts.tunnel.AdResult
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

// Tunnelcasts' additions to Slowcast's show, episode and player screens. Each screen calls in here with
// one line, so upstream changes to those screens merge cleanly.

/** The show's "Download through tunnel" switch, under SORT on the episode list. Off by default. */
@Composable
fun TunnelShowToggle(shows: TunnelShows, podcastUuid: String) {
    val tunneled by remember(podcastUuid) { shows.tunneled(podcastUuid) }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val on = tunneled ?: return
    // Same look and size as the list's other controls.
    LightText(
        text = tunnelToggleLabel(on),
        variant = LightTextVariant.Detail,
        lighten = true,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable { scope.launch { shows.setTunneled(podcastUuid, !on) } }
            .heightIn(min = 48.dp)
            .wrapContentHeight(Alignment.CenterVertically)
            .padding(horizontal = 1f.gridUnitsAsDp()),
    )
}

internal fun tunnelToggleLabel(on: Boolean) =
    if (on) "DOWNLOAD THROUGH TUNNEL: ON" else "DOWNLOAD THROUGH TUNNEL: OFF"

/**
 * On the episode screen of a tunnel show: why its last tunnel download failed, a reminder that it
 * plays only after it's downloaded, and what the ad check found, with DOWNLOAD AGAIN when the
 * download has ads. Nothing for other shows.
 */
@Composable
fun TunnelEpisodeNote(shows: TunnelShows, episode: EpisodeEntity, downloads: DownloadManager) {
    val tunneled by remember(episode.podcastUuid) { shows.tunneled(episode.podcastUuid) }.collectAsState(initial = false)
    val failure by remember(episode.uuid) { shows.failure(episode.uuid) }.collectAsState(initial = null)
    val adCheck by remember(episode.uuid) { shows.adCheck(episode.uuid) }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val padding = Modifier.padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp())
    tunnelEpisodeNote(tunneled, episode.downloadState, failure)?.let {
        LightText(text = it, variant = LightTextVariant.Detail, lighten = true, modifier = padding)
    }
    val shownCheck = adCheck.takeIf { tunneled && episode.downloadState == DownloadState.DONE }
    adCheckNote(shownCheck)?.let {
        LightText(text = it, variant = LightTextVariant.Detail, lighten = true, modifier = padding)
    }
    if (shownCheck?.result == AdResult.HAS_ADS) {
        LightText(
            text = "DOWNLOAD AGAIN",
            variant = LightTextVariant.Detail,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable {
                    scope.launch {
                        downloads.delete(episode.uuid)
                        downloads.enqueue(episode.uuid)
                    }
                }
                .heightIn(min = 48.dp)
                .wrapContentHeight(Alignment.CenterVertically)
                .padding(horizontal = 1f.gridUnitsAsDp()),
        )
    }
}

/** "has ads" or "ad-free" under a tunnel download's row in the episode list. */
@Composable
fun TunnelAdMark(episode: EpisodeEntity) {
    if (episode.downloadState != DownloadState.DONE) return
    val shows = com.jomurgel.pocketcasts.TunnelcastsGraph.tunnelShowsIfRunning() ?: return
    val adCheck by remember(episode.uuid) { shows.adCheck(episode.uuid) }.collectAsState(initial = null)
    adMark(adCheck)?.let { LightText(text = it, variant = LightTextVariant.Detail, lighten = true) }
}

internal fun adMark(record: AdCheckRecord?): String? = when (record?.result) {
    AdResult.HAS_ADS -> "has ads"
    AdResult.AD_FREE -> "ad-free"
    else -> null
}

internal fun adCheckNote(record: AdCheckRecord?): String? {
    record ?: return null
    val file = record.fileMs?.let(::clock)
    val listed = record.listedMs?.let(::clock)
    return when (record.result) {
        AdResult.HAS_ADS -> "Ad check: this download has ads. It's $file long, and the episode is listed at $listed."
        AdResult.AD_FREE -> "Ad check: ad-free. The download is $file long, and the episode is listed at $listed."
        AdResult.NOT_CHECKED -> "Ad check: not checked (${record.reason ?: "no reason given"})."
    }
}

/** 3,733,000 ms as "1:02:13", 2,240,180 ms as "37:20". */
internal fun clock(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val sec = total % 60
    fun two(n: Long) = n.toString().padStart(2, '0')
    return if (h > 0) "$h:${two(m)}:${two(sec)}" else "$m:${two(sec)}"
}

internal fun tunnelEpisodeNote(tunneled: Boolean, downloadState: Int, failure: String?): String? {
    if (!tunneled) return null
    return when (downloadState) {
        DownloadState.DONE -> "This show downloads through the tunnel."
        DownloadState.FAILED -> (failure?.let { "$it " } ?: "") + PLAYS_AFTER_DOWNLOAD
        else -> "This show downloads through the tunnel. $PLAYS_AFTER_DOWNLOAD"
    }
}

/**
 * On the player, when the episode it holds belongs to a tunnel show and isn't downloaded: why it
 * won't play. The player stops on it rather than streaming it directly.
 */
@Composable
fun TunnelPlayerNote(shows: TunnelShows, nowPlaying: NowPlaying?) {
    val podcastUuid = nowPlaying?.podcastUuid
    val tunneled by remember(podcastUuid) {
        if (podcastUuid == null) flowOf(false) else shows.tunneled(podcastUuid)
    }.collectAsState(initial = false)
    tunnelPlayerNote(tunneled, nowPlaying)?.let {
        LightText(text = it, variant = LightTextVariant.Detail)
    }
}

internal fun tunnelPlayerNote(tunneled: Boolean, nowPlaying: NowPlaying?): String? =
    if (tunneled && nowPlaying != null && !nowPlaying.fromDownload) {
        "This show downloads through the tunnel, so this episode plays only after it's downloaded. Tap DOWNLOAD."
    } else {
        null
    }

private const val PLAYS_AFTER_DOWNLOAD = "It plays only after it's downloaded, never streamed directly."
