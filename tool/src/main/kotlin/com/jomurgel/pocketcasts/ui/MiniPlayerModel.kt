package com.jomurgel.pocketcasts.ui

import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.isDownloaded
import com.jomurgel.pocketcasts.playback.NowPlaying
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.PlayerHandle
import com.jomurgel.pocketcasts.playback.tunnelWontStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MiniPlayerUi(
    val title: String,
    val subtitle: String,
    val progress: Float,
    val playing: Boolean,
)

/**
 * The loaded episode when there is one. Otherwise Up Next's head, which may
 * have been started on another device, read from what's stored for it.
 */
internal fun miniPlayerUi(
    nowPlaying: NowPlaying?,
    playing: Boolean,
    positionMs: Long,
    durationMs: Long,
    head: QueueItem?,
    headEpisode: EpisodeEntity?,
    headShow: String,
): MiniPlayerUi? {
    val stored = headEpisode?.takeIf { it.uuid == (nowPlaying?.episodeUuid ?: head?.episodeUuid) }
    val title: String
    val show: String
    val positionSec: Long
    val durationSec: Long
    if (nowPlaying != null) {
        title = nowPlaying.episodeTitle
        show = nowPlaying.podcastTitle
        positionSec = positionMs / 1000
        durationSec = (durationMs / 1000).takeIf { it > 0 } ?: stored?.durationSec ?: 0
    } else {
        head ?: return null
        title = head.title
        show = headShow
        positionSec = stored?.positionSec ?: 0
        durationSec = stored?.durationSec ?: 0
    }
    val leftSec = (durationSec - positionSec).coerceAtLeast(0)
    val subtitle = listOfNotNull(
        show.takeIf { it.isNotBlank() },
        leftSec.takeIf { durationSec > 0 }?.let { "${formatDuration(it)} left" },
    ).joinToString(" · ")
    val progress = if (durationSec > 0) positionSec.toFloat() / durationSec else 0f
    return MiniPlayerUi(title, subtitle, progress.coerceIn(0f, 1f), playing && nowPlaying != null)
}

/**
 * Feeds the bar at the foot of each screen. One per process, so moving
 * between screens doesn't restart its flows or lose a tap in flight.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MiniPlayerModel(
    private val controller: PlaybackController,
    upNextQueue: UpNextQueue,
    private val library: LibraryRepository,
    private val gate: StreamGate,
    private val scope: CoroutineScope,
) {
    private val queue = upNextQueue.queue

    private fun upNextHead(): String? = queue.value.firstOrNull()?.episodeUuid

    private val head = upNextQueue.queue.map { it.firstOrNull() }.distinctUntilChanged()

    private val headEpisode = combine(controller.nowPlaying, head) { playing, first ->
        playing?.episodeUuid ?: first?.episodeUuid
    }
        .distinctUntilChanged()
        .flatMapLatest { uuid -> if (uuid == null) flowOf(null) else library.observeEpisode(uuid) }

    private val headShow = head.map { it?.podcastUuid }
        .distinctUntilChanged()
        .map { uuid -> uuid?.let { library.podcastTitle(it) } ?: "" }

    private val playing = combine(controller.isPlaying, controller.isPreparing) { playing, preparing ->
        playing || preparing
    }

    private val stored = combine(head, headEpisode, headShow) { first, episode, show -> Triple(first, episode, show) }

    val state: StateFlow<MiniPlayerUi?> = combine(
        controller.nowPlaying,
        playing,
        controller.shownPositionMs,
        controller.durationMs,
        stored,
    ) { nowPlaying, isPlaying, positionMs, durationMs, (first, episode, show) ->
        miniPlayerUi(nowPlaying, isPlaying, positionMs, durationMs, first, episode, show)
    }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    /**
     * Plays or pauses without leaving the screen. Nothing is loaded yet when
     * the queue came from another device, so the first tap connects the
     * player and starts the head. [onUnavailable] runs when the player can't
     * connect, so the caller can open the player and its error.
     */
    fun playPause(newHandle: () -> PlayerHandle, onUnavailable: () -> Unit) {
        scope.launch {
            val attached = try {
                controller.attach(newHandle)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!attached) {
                onUnavailable()
                return@launch
            }
            if (controller.isPlaying.value || controller.isPreparing.value) {
                controller.togglePlayPause()
                return@launch
            }
            val uuid = controller.nowPlaying.value?.episodeUuid ?: upNextHead()
            val downloaded = uuid?.let { library.episode(it) }?.isDownloaded ?: false
            val tunnelOnly = controller.tunnelWontStream(uuid?.let { library.episode(it) }) // Tunnelcasts
            gate.guard(downloaded || tunnelOnly) {
                if (controller.nowPlaying.value == null) controller.playFromQueue() else controller.togglePlayPause()
            }
            if (tunnelOnly) onUnavailable() // Tunnelcasts: opens the player, whose tunnel note says why it can't play
        }
    }

    private companion object {
        // Long enough to ride out a screen change without restarting.
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
