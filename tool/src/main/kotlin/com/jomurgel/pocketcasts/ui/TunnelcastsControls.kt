package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.TunnelShows
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.playback.NowPlaying
import com.jomurgel.pocketcasts.tunnel.AdCheckRecord
import com.jomurgel.pocketcasts.tunnel.AdResult
import com.jomurgel.pocketcasts.ui.components.RowEnd
import com.jomurgel.pocketcasts.ui.components.SectionLabel
import com.jomurgel.pocketcasts.ui.components.SettingsRow
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

// Tunnelcasts' additions to Slowcast's show settings, show, episode and player screens. Each screen
// calls in here with one line, so upstream changes to those screens merge cleanly. They use
// Slowcast's own rows and text styles, so they look like the rest of the screen.

/** The show's "Download through tunnel" switch, in its own section of the show's settings. Off by default. */
@Composable
fun TunnelShowToggle(shows: TunnelShows, podcastUuid: String) {
    val tunneled by remember(podcastUuid) { shows.tunneled(podcastUuid) }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val on = tunneled ?: return
    SectionLabel("TUNNEL")
    SettingsRow(
        label = "Download through tunnel",
        onClick = { scope.launch { shows.setTunneled(podcastUuid, !on) } },
        end = RowEnd.Toggle(on),
    )
}

/**
 * On the episode screen of a tunnel show: why its last tunnel download failed, a reminder that it
 * plays only after it's downloaded, and what the ad check found, with "Download again" when the
 * download has ads. Nothing for other shows.
 */
@Composable
fun TunnelEpisodeNote(shows: TunnelShows, episode: EpisodeEntity, downloads: DownloadManager) {
    val tunneled by remember(episode.podcastUuid) { shows.tunneled(episode.podcastUuid) }.collectAsState(initial = false)
    val failure by remember(episode.uuid) { shows.failure(episode.uuid) }.collectAsState(initial = null)
    val adCheck by remember(episode.uuid) { shows.adCheck(episode.uuid) }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    tunnelEpisodeNote(tunneled, episode.downloadState, failure)?.let { Note(it) }
    val shownCheck = adCheck.takeIf { tunneled && episode.downloadState == DownloadState.DONE }
    adCheckNote(shownCheck)?.let { Note(it) }
    if (shownCheck?.result == AdResult.HAS_ADS) {
        SettingsRow(
            label = "Download again",
            onClick = {
                scope.launch {
                    downloads.delete(episode.uuid)
                    downloads.enqueue(episode.uuid)
                }
            },
        )
    }
}

@Composable
private fun Note(text: String) {
    SlowText(
        text = text,
        style = SlowStyle.META,
        secondary = true,
        modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 20.lp3Dp()),
    )
}

/** "has ads" or "ad-free" under a tunnel download's row on the show's screen, or null. */
@Composable
fun tunnelAdMark(episode: EpisodeEntity): String? {
    if (episode.downloadState != DownloadState.DONE) return null
    val shows = com.jomurgel.pocketcasts.TunnelcastsGraph.tunnelShowsIfRunning() ?: return null
    val adCheck by remember(episode.uuid) { shows.adCheck(episode.uuid) }.collectAsState(initial = null)
    return adMark(adCheck)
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
        SlowText(it, SlowStyle.META, secondary = true, modifier = Modifier.padding(top = 12.lp3Dp()))
    }
}

internal fun tunnelPlayerNote(tunneled: Boolean, nowPlaying: NowPlaying?): String? =
    if (tunneled && nowPlaying != null && !nowPlaying.fromDownload) {
        "This show downloads through the tunnel, so this episode plays only after it's downloaded. Download it from the menu."
    } else {
        null
    }

private const val PLAYS_AFTER_DOWNLOAD = "It plays only after it's downloaded, never streamed directly."

/**
 * "Set up tunnel" under the sign-in form. Signed out, Slowcast has no way to Settings, so this
 * is how the tunnel gets set up before signing in. Kept short so it still fits under the form
 * when a sign-in error shows.
 */
@Composable
fun TunnelSignInRow(onClick: () -> Unit) {
    SlowText(
        "Set up tunnel",
        SlowStyle.TITLE,
        maxLines = 1,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.lp3Dp())
            .lightClickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 20.lp3Dp()),
    )
}
