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
import com.jomurgel.pocketcasts.data.TunnelShows
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.launch

// Tunnelcasts' additions to Slowcast's show and episode screens. Each screen calls in here with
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
 * On the episode screen of a tunnel show: why its last tunnel download failed, and a reminder
 * that playing it without a download streams it directly. Nothing for other shows.
 */
@Composable
fun TunnelEpisodeNote(shows: TunnelShows, episode: EpisodeEntity) {
    val tunneled by remember(episode.podcastUuid) { shows.tunneled(episode.podcastUuid) }.collectAsState(initial = false)
    val failure by remember(episode.uuid) { shows.failure(episode.uuid) }.collectAsState(initial = null)
    tunnelEpisodeNote(tunneled, episode.downloadState, failure)?.let {
        LightText(
            text = it,
            variant = LightTextVariant.Detail,
            lighten = true,
            modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        )
    }
}

internal fun tunnelEpisodeNote(tunneled: Boolean, downloadState: Int, failure: String?): String? {
    if (!tunneled) return null
    return when (downloadState) {
        DownloadState.DONE, DownloadState.QUEUED, DownloadState.DOWNLOADING -> "This show downloads through the tunnel."
        DownloadState.FAILED -> (failure?.let { "$it " } ?: "") + STREAMS_DIRECTLY
        else -> "This show downloads through the tunnel. $STREAMS_DIRECTLY"
    }
}

private const val STREAMS_DIRECTLY = "Playing it before it's downloaded streams it directly, not through the tunnel."
